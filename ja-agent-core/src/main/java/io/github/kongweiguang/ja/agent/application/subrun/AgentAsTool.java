/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application.subrun;

import io.github.kongweiguang.ja.agent.application.SubRunExecutor;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfile;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.domain.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.domain.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolFlags;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonArray;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

/**
 * Lightweight adapter exposing a named {@link RunProfile} as a regular {@link AgentTool} so a
 * parent agent can delegate to a specialized sub-agent through a standard typed tool call.
 *
 * <p>Spawning delegates through {@link SubRunExecutor}, inheriting all depth, concurrency,
 * permission-intersection, and cancellation-propagation invariants without introducing a separate
 * multi-agent framework layer.
 *
 * @author kongweiguang
 */
public final class AgentAsTool implements AgentTool {
    private static final int MAX_TASK_LENGTH = 20_000;
    private static final int MAX_BACKGROUND_LENGTH = 8_000;
    private static final int MAX_TOOL_NAME_LENGTH = 64;
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
    private static final Set<String> ALLOWED_FIELDS = Set.of("task", "backgroundSummary");
    private static final ToolFlags FLAGS = ToolFlags.builder()
            .readOnly(false)
            .concurrencySafe(true)
            .evictable(false)
            .prunable(false)
            .replayPolicy(ReplayPolicy.NEVER)
            .build();

    private final RunProfile targetProfile;
    private final ToolDefinition definition;
    private final boolean inheritContext;
    private final Duration timeout;
    private final SubRunExecutor executor;
    private final Function<RunKey, Optional<SubRunParentScope>> parentScopeResolver;

    /**
     * Wraps {@code targetProfile} as a tool with a derived name, isolated context, and default
     * 60-second wait timeout.
     *
     * @param targetProfile specialized child profile to invoke
     * @param executor sub-run application service
     * @param parentScopeResolver resolves the calling parent run's frozen profile and depth
     */
    public AgentAsTool(
            RunProfile targetProfile,
            SubRunExecutor executor,
            Function<RunKey, Optional<SubRunParentScope>> parentScopeResolver) {
        this(
                targetProfile,
                defaultToolName(Objects.requireNonNull(targetProfile, "targetProfile").id()),
                defaultDescription(targetProfile),
                false,
                DEFAULT_TIMEOUT,
                executor,
                parentScopeResolver);
    }

    /**
     * Wraps {@code targetProfile} as a tool with explicit tool metadata and waiting policy.
     *
     * @param targetProfile specialized child profile to invoke
     * @param toolName non-blank model-facing tool name
     * @param description non-blank model-facing tool description
     * @param inheritContext whether the child inherits a frozen snapshot of the parent context
     * @param timeout bounded wait duration for the child run to finish
     * @param executor sub-run application service
     * @param parentScopeResolver resolves the calling parent run's frozen profile and depth
     */
    public AgentAsTool(
            RunProfile targetProfile,
            String toolName,
            String description,
            boolean inheritContext,
            Duration timeout,
            SubRunExecutor executor,
            Function<RunKey, Optional<SubRunParentScope>> parentScopeResolver) {
        this.targetProfile = Objects.requireNonNull(targetProfile, "targetProfile");
        if (toolName == null || toolName.isBlank()) {
            throw JaException.invalidArgument("toolName cannot be blank");
        }
        if (description == null || description.isBlank()) {
            throw JaException.invalidArgument("description cannot be blank");
        }
        this.timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw JaException.invalidArgument("timeout must be positive");
        }
        this.inheritContext = inheritContext;
        this.executor = Objects.requireNonNull(executor, "executor");
        this.parentScopeResolver =
                Objects.requireNonNull(parentScopeResolver, "parentScopeResolver");
        this.definition = new ToolDefinition(toolName.strip(), description.strip(), toolSchema());
    }

    /** Returns the specialized profile invoked by this tool adapter. */
    public RunProfile targetProfile() {
        return targetProfile;
    }

    @Override
    public ToolDefinition definition() {
        return definition;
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
            return SubRunToolSupport.error("Agent tool invocation was cancelled");
        }
        String unknown = SubRunToolSupport.firstUnknownField(arguments, ALLOWED_FIELDS);
        if (unknown != null) {
            return SubRunToolSupport.error(
                    "Invalid " + definition.name() + " arguments: unsupported field '" + unknown + "'");
        }
        JsonValue taskValue = arguments.get("task");
        if (!(taskValue instanceof JsonString taskString)) {
            return SubRunToolSupport.error(
                    "Invalid " + definition.name() + " arguments: 'task' must be a string");
        }
        String task = taskString.value();
        if (task.isBlank() || task.length() > MAX_TASK_LENGTH) {
            return SubRunToolSupport.error(
                    "Invalid " + definition.name() + " arguments: 'task' must contain 1 to 20000 characters");
        }
        String backgroundSummary = null;
        if (arguments.containsKey("backgroundSummary")) {
            JsonValue bgValue = arguments.get("backgroundSummary");
            if (!(bgValue instanceof JsonString bgString)) {
                return SubRunToolSupport.error(
                        "Invalid " + definition.name() + " arguments: 'backgroundSummary' must be a string");
            }
            if (bgString.value().length() > MAX_BACKGROUND_LENGTH) {
                return SubRunToolSupport.error(
                        "Invalid " + definition.name()
                                + " arguments: 'backgroundSummary' must not exceed 8000 characters");
            }
            backgroundSummary = bgString.value();
        }
        String finalBackground = backgroundSummary;
        CompletableFuture<ToolResult> future = new CompletableFuture<>();
        Thread.ofVirtual()
                .name("ja-agent-tool-" + targetProfile.id())
                .start(() -> future.complete(
                        invokeChild(context.runKey(), task, finalBackground, effectiveCancel)));
        return future;
    }

    /** Spawns and waits for the wrapped profile run, aborting cleanly if cancelled before exit. */
    private ToolResult invokeChild(
            RunKey parentRun,
            String task,
            String backgroundSummary,
            CancellationToken cancellation) {
        ChildRunHandle<String> handle = null;
        try {
            SubRunParentScope scope = parentScopeResolver.apply(parentRun)
                    .orElseThrow(() -> new IllegalStateException(
                            "Parent run scope not available: " + parentRun.runId()));
            ChildRunRequest<String> request = new ChildRunRequest<>(
                    targetProfile.id(),
                    UserMessage.text(task),
                    backgroundSummary,
                    inheritContext,
                    null);
            handle = executor.spawn(
                    parentRun, scope.profile(), scope.depth(), request, cancellation);
            ChildWaitResult waitResult = executor.waitForChildren(
                    parentRun, List.of(handle.childRunKey()), true, timeout, cancellation);
            if (waitResult.timedOut()) {
                return ToolResult.error(SubRunToolSupport.sanitize(
                        "Sub-agent '" + targetProfile.id() + "' timed out after "
                                + timeout.toSeconds() + "s (childRunId="
                                + handle.childRunKey().runId() + ")"));
            }
            if (waitResult.outcomes().isEmpty()) {
                return ToolResult.error(SubRunToolSupport.sanitize(
                        "Sub-agent '" + targetProfile.id() + "' returned no outcome"));
            }
            ChildOutcomeSummary outcome = waitResult.outcomes().getFirst();
            if (outcome.state() == RunState.COMPLETED) {
                if (outcome.structuredValue() != null) {
                    return ToolResult.text(SubRunToolSupport.json(outcome.structuredValue()));
                }
                return ToolResult.text(SubRunToolSupport.boundSummary(outcome.summaryText()));
            }
            String detail = outcome.errorMessage() == null || outcome.errorMessage().isBlank()
                    ? outcome.state().name()
                    : outcome.state().name() + ": " + outcome.errorMessage();
            return ToolResult.error(SubRunToolSupport.sanitize(
                    "Sub-agent '" + targetProfile.id() + "' ended with " + detail));
        } catch (RuntimeException error) {
            if (handle != null && cancellation.isCancelled()) {
                try {
                    handle.abort();
                } catch (RuntimeException ignored) {
                    // Best-effort abort on cancellation; report the primary cancellation error.
                }
            }
            return ToolResult.error(SubRunToolSupport.sanitize(
                    "Failed to run sub-agent '" + targetProfile.id() + "': "
                            + SubRunToolSupport.safeMessage(error)));
        }
    }

    /** Derives a provider-safe tool name from a profile identifier. */
    private static String defaultToolName(String profileId) {
        StringBuilder builder = new StringBuilder("agent_");
        for (int index = 0; index < profileId.length() && builder.length() < MAX_TOOL_NAME_LENGTH; index++) {
            char character = profileId.charAt(index);
            if ((character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z')
                    || (character >= '0' && character <= '9')
                    || character == '_'
                    || character == '-') {
                builder.append(character);
            } else {
                builder.append('_');
            }
        }
        return builder.toString();
    }

    /** Derives a concise model-facing description from the target profile. */
    private static String defaultDescription(RunProfile profile) {
        if (profile.description() != null && !profile.description().isBlank()) {
            return profile.description();
        }
        return "Delegate a task to the specialized agent profile '" + profile.displayName() + "'.";
    }

    /** Builds the minimal invocation schema accepting a task and optional background summary. */
    private static JsonObject toolSchema() {
        JsonObject properties = JsonObject.builder()
                .put("task", JsonObject.builder()
                        .put("type", "string")
                        .put("minLength", 1)
                        .put("maxLength", MAX_TASK_LENGTH)
                        .build())
                .put("backgroundSummary", JsonObject.builder()
                        .put("type", "string")
                        .put("maxLength", MAX_BACKGROUND_LENGTH)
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
