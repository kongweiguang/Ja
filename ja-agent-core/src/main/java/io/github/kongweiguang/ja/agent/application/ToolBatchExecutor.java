/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ToolCall;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationToken;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalResolution;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenCallDisposition;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.run.RunContext;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.tool.AgentTool;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.domain.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import io.github.kongweiguang.ja.agent.domain.tool.ToolUpdateSink;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Two-phase tool batch executor: preflight freezes every call, then execution or approval resume
 * runs only eligible frozen calls while finalizing all results in exact original assistant order.
 *
 * @author kongweiguang
 */
final class ToolBatchExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolBatchExecutor.class);
    private static final String ABORTED_MESSAGE = "Operation aborted";
    private static final int MAX_ERROR_CHARS = 4_096;

    private final AgentRuntime runtime;
    private final ApprovalPolicy approvalPolicy;
    private final Clock clock;
    private final ToolBatchPreflight preflight;

    /** Creates an executor with the default approval policy and system UTC clock. */
    ToolBatchExecutor(AgentRuntime runtime) {
        this(runtime, ApprovalPolicy.defaults(), Clock.systemUTC());
    }

    /** Creates an executor with an explicit approval policy and deterministic clock. */
    ToolBatchExecutor(AgentRuntime runtime, ApprovalPolicy approvalPolicy, Clock clock) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.preflight = new ToolBatchPreflight(this.runtime, this.approvalPolicy, this.clock);
    }

    /** Runs a complete assistant tool batch without executing truncated or invalid calls. */
    BatchResult execute(
            DefaultAgentRun run,
            RunContext context,
            AssistantMessage assistantMessage,
            CancellationToken cancellation) {
        Objects.requireNonNull(run, "run");
        SessionKey sessionKey = run.session().key();
        SessionSnapshot snapshot = run.session().snapshot();
        // Legacy callers never persist approvals; a non-null placeholder keeps preflight valid
        // when a synthetic run has no committed assistant tip so we can fail with the explicit
        // suspension error below instead of a persistence validation error.
        String expectedTipEntryId = snapshot.tipEntryId() == null
                ? "uncommitted-assistant"
                : snapshot.tipEntryId();
        PreparedToolBatch prepared = preflight.prepare(
                sessionKey,
                context,
                assistantMessage,
                snapshot.version(),
                expectedTipEntryId,
                cancellation);
        if (prepared.requiresApproval()) {
            throw JaException.internalError(
                    "Approval-requiring batch must be suspended by AgentLoop", null);
        }
        return executePrepared(run, sessionKey, context, prepared, cancellation);
    }

    /** Converts every call from a length-truncated assistant message into an explicit non-executed error. */
    BatchResult failTruncated(
            DefaultAgentRun run, RunContext context, AssistantMessage assistantMessage) {
        return failNotExecuted(
                run,
                context,
                assistantMessage,
                "Tool call was not executed because the response hit the output token limit and its "
                        + "arguments may be truncated. Re-issue the call with complete arguments.");
    }

    /** Closes every visible call without execution for provider error or cancellation terminal paths. */
    BatchResult failNotExecuted(
            DefaultAgentRun run,
            RunContext context,
            AssistantMessage assistantMessage,
            String reason) {
        SessionKey sessionKey = run.session().key();
        List<Plan> plans = new ArrayList<>();
        for (ToolCall call : assistantMessage.toolCalls()) {
            ToolCallContext callContext = ToolBatchPreflight.toolCallContext(sessionKey, context, call);
            ToolResult immediateResult = ToolResult.error(safeError(
                    "Tool call '" + call.name() + "': " + reason));
            run.emit(new AgentEvent.ToolExecutionStart(
                    context.sessionId(), context.runId(), call.id(), call.name(), call.arguments()));
            AgentTool tool = runtime.tools().find(call.name()).orElse(null);
            plans.add(new Plan(callContext, call, call.arguments(), tool, immediateResult, true));
        }
        List<CompletedCall> completed = new ArrayList<>();
        for (Plan plan : plans) {
            completed.add(finalize(run, plan, new RawResult(plan.immediateResult(), plan.lockedError())));
        }
        return batchResult(completed, false);
    }

    /**
     * Executes a non-suspended preflight batch, emitting execution events only for calls starting
     * now and finalizing every original call, including frozen immediate errors, in original order.
     *
     * @param run owning run used for event publication
     * @param sessionKey tenant-scoped session identity attached to every tool call context
     * @param context immutable run context
     * @param batch frozen preflight result without pending approvals
     * @param cancellation cooperative cancellation token
     * @return original-order batch outcome
     */
    BatchResult executePrepared(
            DefaultAgentRun run,
            SessionKey sessionKey,
            RunContext context,
            PreparedToolBatch batch,
            CancellationToken cancellation) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(sessionKey, "sessionKey");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(cancellation, "cancellation");
        if (batch.requiresApproval()) {
            throw JaException.internalError(
                    "Approval-requiring batch must be suspended by AgentLoop", null);
        }
        List<FrozenToolCall> ordered = new ArrayList<>(batch.calls());
        ordered.sort(Comparator.comparingInt(FrozenToolCall::callIndex));
        List<Plan> plans = new ArrayList<>(ordered.size());
        for (FrozenToolCall frozen : ordered) {
            plans.add(planForPrepared(sessionKey, context, frozen));
        }
        List<CompletedCall> completed = executePlans(run, plans, cancellation, true);
        return batchResult(completed, true);
    }

    /**
     * Resumes a previously suspended frozen batch, executing approved and allowed calls at most
     * once while denied, expired, stale, or malformed calls produce explicit unexecuted errors.
     *
     * @param run owning resumed run used for event publication
     * @param context immutable run context
     * @param batch durable frozen batch checkpoint
     * @param resolutions terminal approval decisions indexed by approval identity
     * @param cancellation cooperative cancellation token
     * @return original-order batch outcome
     */
    BatchResult executeApproved(
            DefaultAgentRun run,
            RunContext context,
            SuspendedToolBatch batch,
            List<ApprovalResolution> resolutions,
            CancellationToken cancellation) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(batch, "batch");
        Objects.requireNonNull(resolutions, "resolutions");
        Objects.requireNonNull(cancellation, "cancellation");
        Map<String, ApprovalResolution> resolutionsById = indexResolutions(resolutions);
        boolean policyMatches = Objects.equals(batch.policyRevision(), approvalPolicy.policyRevision());
        List<FrozenToolCall> ordered = new ArrayList<>(batch.calls());
        ordered.sort(Comparator.comparingInt(FrozenToolCall::callIndex));
        List<Plan> plans = new ArrayList<>(ordered.size());
        for (FrozenToolCall frozen : ordered) {
            try {
                plans.add(planForApproved(
                        batch.sessionKey(), context, frozen, policyMatches, resolutionsById));
            } catch (RuntimeException error) {
                ToolCall call = frozen.originalCall();
                ToolCallContext callContext =
                        ToolBatchPreflight.toolCallContext(batch.sessionKey(), context, call);
                AgentTool registered = runtime.tools().find(call.name()).orElse(null);
                plans.add(rejectedPlan(
                        callContext,
                        call,
                        frozen.effectiveArguments(),
                        registered,
                        "Tool approval verification failed: " + safeMessage(error)));
            }
        }
        List<CompletedCall> completed = executePlans(run, plans, cancellation, false);
        return batchResult(completed, true);
    }

    /** Builds one execution plan from a non-suspended preflight decision. */
    private Plan planForPrepared(SessionKey sessionKey, RunContext context, FrozenToolCall frozen) {
        ToolCall call = frozen.originalCall();
        ToolCallContext callContext = ToolBatchPreflight.toolCallContext(sessionKey, context, call);
        AgentTool tool = runtime.tools().find(call.name()).orElse(null);
        if (frozen.disposition() == FrozenCallDisposition.IMMEDIATE_ERROR) {
            return new Plan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    frozen.immediateResult(),
                    true);
        }
        if (frozen.disposition() == FrozenCallDisposition.REQUIRE_APPROVAL) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    "Approval resolution missing; tool not executed");
        }
        if (tool == null) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    null,
                    "Tool is no longer registered; tool not executed");
        }
        if (frozen.toolDefinitionFingerprint() != null
                && !Objects.equals(
                        frozen.toolDefinitionFingerprint(),
                        ToolBatchPreflight.computeToolFingerprint(tool))) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    "Tool definition changed since preflight; tool not executed");
        }
        return new Plan(callContext, call, frozen.effectiveArguments(), tool, null, false);
    }

    /** Builds one resume execution plan honoring policy revision, decisions, and tool freshness. */
    private Plan planForApproved(
            SessionKey sessionKey,
            RunContext context,
            FrozenToolCall frozen,
            boolean policyMatches,
            Map<String, ApprovalResolution> resolutionsById) {
        ToolCall call = frozen.originalCall();
        ToolCallContext callContext = ToolBatchPreflight.toolCallContext(sessionKey, context, call);
        AgentTool registeredTool = runtime.tools().find(call.name()).orElse(null);
        if (frozen.disposition() == FrozenCallDisposition.IMMEDIATE_ERROR) {
            return new Plan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    registeredTool,
                    frozen.immediateResult(),
                    true);
        }
        if (!policyMatches) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    registeredTool,
                    "Approval policy revision changed; re-approval required");
        }
        if (frozen.disposition() == FrozenCallDisposition.REQUIRE_APPROVAL) {
            ApprovalResolution resolution = resolutionsById.get(frozen.approvalId());
            if (resolution == null) {
                return rejectedPlan(
                        callContext,
                        call,
                        frozen.effectiveArguments(),
                        registeredTool,
                        "Approval resolution missing; tool not executed");
            }
            return switch (resolution.decision()) {
                case DENY -> {
                    String message = "Tool call denied by " + resolution.decidedBy();
                    if (!resolution.reason().isBlank()) {
                        message += ": " + resolution.reason();
                    }
                    yield new Plan(
                            callContext,
                            call,
                            frozen.effectiveArguments(),
                            registeredTool,
                            ToolResult.error(safeError(message)),
                            true);
                }
                case EXPIRED -> rejectedPlan(
                        callContext,
                        call,
                        frozen.effectiveArguments(),
                        registeredTool,
                        "Tool call approval expired; tool not executed");
                case APPROVE -> planApprovedExecution(callContext, call, frozen, registeredTool);
            };
        }
        return planApprovedExecution(callContext, call, frozen, registeredTool);
    }

    /** Verifies tool freshness and frozen arguments before allowing an approved/allowed resume call. */
    private Plan planApprovedExecution(
            ToolCallContext callContext,
            ToolCall call,
            FrozenToolCall frozen,
            AgentTool tool) {
        if (tool == null) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    null,
                    "Tool is no longer registered; tool not executed");
        }
        String currentFingerprint = ToolBatchPreflight.computeToolFingerprint(tool);
        if (!Objects.equals(frozen.toolDefinitionFingerprint(), currentFingerprint)) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    "Tool definition changed since approval; tool not executed");
        }
        List<String> errors = validate(tool, frozen.effectiveArguments());
        if (!errors.isEmpty()) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    "Tool arguments failed Schema validation: " + String.join("; ", errors));
        }
        return new Plan(callContext, call, frozen.effectiveArguments(), tool, null, false);
    }

    /** Validates frozen arguments through the replaceable Schema port. */
    private List<String> validate(AgentTool tool, JsonObject arguments) {
        List<String> errors = runtime.schemaValidator().validate(tool.definition().parameters(), arguments);
        return errors == null ? List.of("Schema validator returned no validation result") : errors;
    }

    /** Creates an explicit locked error plan that can never invoke a tool. */
    private static Plan rejectedPlan(
            ToolCallContext context,
            ToolCall call,
            JsonObject arguments,
            AgentTool tool,
            String message) {
        return new Plan(
                context,
                call,
                arguments,
                tool,
                ToolResult.error(safeError(message)),
                true);
    }

    /** Indexes decisions by approval identity and rejects ambiguous duplicate decisions. */
    private static Map<String, ApprovalResolution> indexResolutions(
            List<ApprovalResolution> resolutions) {
        Map<String, ApprovalResolution> indexed = new LinkedHashMap<>();
        for (ApprovalResolution resolution : resolutions) {
            Objects.requireNonNull(resolution, "resolution");
            if (indexed.putIfAbsent(resolution.approvalId(), resolution) != null) {
                throw JaException.invalidArgument(
                        "Duplicate approval resolution: " + resolution.approvalId());
            }
        }
        return indexed;
    }

    /** Selects parallel or sequential dispatch while preserving original-order finalization. */
    private List<CompletedCall> executePlans(
            DefaultAgentRun run,
            List<Plan> plans,
            CancellationToken cancellation,
            boolean startRejectedCalls) {
        boolean parallel = runtime.toolExecutionMode() == ToolExecutionMode.PARALLEL
                && plans.stream()
                        .filter(Plan::isExecutable)
                        .allMatch(plan -> plan.tool().executionMode() == ToolExecutionMode.PARALLEL);
        return parallel
                ? executeParallel(run, plans, cancellation, startRejectedCalls)
                : executeSequential(run, plans, cancellation, startRejectedCalls);
    }

    /** Executes eligible plans on bounded named virtual threads, then finalizes in assistant order. */
    private List<CompletedCall> executeParallel(
            DefaultAgentRun run,
            List<Plan> plans,
            CancellationToken cancellation,
            boolean startRejectedCalls) {
        int maximumThreads = Math.max(1, plans.size());
        try (ExecutorService executor = new ThreadPoolExecutor(
                0,
                maximumThreads,
                1L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new NamedVirtualThreadFactory("ja-tool-" + run.runId() + "-"))) {
            Map<Plan, Future<RawResult>> futures = new IdentityHashMap<>();
            List<Plan> toDispatch = new ArrayList<>();
            for (Plan plan : plans) {
                if (!plan.isExecutable()) {
                    if (startRejectedCalls) {
                        emitStart(run, plan);
                    }
                } else if (startRejectedCalls || !cancellation.isCancelled()) {
                    emitStart(run, plan);
                    toDispatch.add(plan);
                }
            }
            for (Plan plan : toDispatch) {
                futures.put(plan, executor.submit(() -> executeRaw(run, plan, cancellation)));
            }
            List<CompletedCall> completed = new ArrayList<>();
            for (Plan plan : plans) {
                RawResult raw;
                if (!plan.isExecutable()) {
                    raw = new RawResult(plan.immediateResult(), plan.lockedError());
                } else {
                    Future<RawResult> future = futures.get(plan);
                    raw = future == null
                            ? new RawResult(ToolResult.error(ABORTED_MESSAGE), true)
                            : await(future, cancellation);
                }
                completed.add(finalize(run, plan, raw));
            }
            return completed;
        }
    }

    /** Executes one plan at a time while closing every immediate or aborted call in original order. */
    private List<CompletedCall> executeSequential(
            DefaultAgentRun run,
            List<Plan> plans,
            CancellationToken cancellation,
            boolean startRejectedCalls) {
        List<CompletedCall> completed = new ArrayList<>();
        for (Plan plan : plans) {
            RawResult raw;
            if (!plan.isExecutable()) {
                if (startRejectedCalls) {
                    emitStart(run, plan);
                }
                raw = new RawResult(plan.immediateResult(), plan.lockedError());
            } else if (cancellation.isCancelled()) {
                if (startRejectedCalls) {
                    emitStart(run, plan);
                }
                raw = new RawResult(ToolResult.error(ABORTED_MESSAGE), true);
            } else {
                emitStart(run, plan);
                raw = executeRaw(run, plan, cancellation);
            }
            completed.add(finalize(run, plan, raw));
        }
        return completed;
    }

    /** Publishes one execution-start boundary for a call that is beginning execution or finalization. */
    private static void emitStart(DefaultAgentRun run, Plan plan) {
        run.emit(new AgentEvent.ToolExecutionStart(
                plan.context().sessionId(),
                plan.context().runId(),
                plan.call().id(),
                plan.call().name(),
                plan.arguments()));
    }

    /** Executes one tool and races its asynchronous result against explicit cooperative cancellation. */
    private RawResult executeRaw(DefaultAgentRun run, Plan plan, CancellationToken cancellation) {
        long startedAt = System.nanoTime();
        AtomicBoolean terminated = new AtomicBoolean();
        CompletableFuture<ToolResult> outcome = new CompletableFuture<>();
        ToolUpdateSink updates = partial -> publishUpdate(run, plan, partial, terminated);
        AutoCloseable registration = cancellation.onCancel(() -> {
            terminated.set(true);
            outcome.completeExceptionally(JaException.cancelled(cancellation.reason()));
        });
        try {
            cancellation.throwIfCancelled();
            runtime.toolExecutor().execute(
                    () -> invokeTool(plan, cancellation, updates, outcome, terminated));
            ToolResult result = outcome.join();
            return new RawResult(result.withDuration(elapsedSince(startedAt)));
        } catch (Throwable error) {
            Duration duration = elapsedSince(startedAt);
            if (cancellation.isCancelled()) {
                return new RawResult(
                        ToolResult.error(
                                        ABORTED_MESSAGE + "; the running tool outcome may be unknown")
                                .withDuration(duration),
                        true);
            }
            return new RawResult(ToolResult.error(safeError(
                            "Tool execution failed: " + safeMessage(unwrap(error))))
                    .withDuration(duration));
        } finally {
            terminated.set(true);
            closeRegistration(registration);
        }
    }

    /**
     * Invokes user code on the separate tool executor so a synchronous blocking call cannot prevent the
     * waiting run thread from observing cancellation and closing the remaining batch.
     */
    private static void invokeTool(
            Plan plan,
            CancellationToken cancellation,
            ToolUpdateSink updates,
            CompletableFuture<ToolResult> outcome,
            AtomicBoolean terminated) {
        if (terminated.get() || cancellation.isCancelled()) {
            return;
        }
        try {
            CompletionStage<ToolResult> stage = plan.tool().execute(
                    plan.context(), plan.arguments(), cancellation, updates);
            if (stage == null) {
                throw JaException.internalError("Tool returned a null CompletionStage", null);
            }
            stage.whenComplete((result, error) -> {
                terminated.set(true);
                if (error != null) {
                    outcome.completeExceptionally(unwrap(error));
                } else if (result == null) {
                    outcome.completeExceptionally(
                            JaException.internalError("Tool returned a null result", null));
                } else {
                    outcome.complete(result);
                }
            });
        } catch (Throwable error) {
            terminated.set(true);
            outcome.completeExceptionally(error);
        }
    }

    /** Publishes projected progressive output without allowing a broken observer to fail the tool. */
    private void publishUpdate(
            DefaultAgentRun run, Plan plan, ToolResult partial, AtomicBoolean terminated) {
        if (partial == null || terminated.get()) {
            return;
        }
        try {
            ToolResult projected = runtime.toolOutputProjector().project(
                    plan.context(), plan.tool(), partial);
            run.emit(new AgentEvent.ToolExecutionUpdate(
                    plan.context().sessionId(),
                    plan.context().runId(),
                    plan.call().id(),
                    plan.call().name(),
                    projected));
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Tool update projection failed for {}: {}",
                    plan.call().name(),
                    safeMessage(error));
        }
    }

    /** Applies after-call middleware and output protection before emitting and mapping the final result. */
    private CompletedCall finalize(DefaultAgentRun run, Plan plan, RawResult raw) {
        ToolResult result = Objects.requireNonNull(raw.result(), "raw result");
        if (plan.tool() != null) {
            try {
                for (AgentMiddleware middleware : runtime.middlewares()) {
                    result = Objects.requireNonNull(
                            middleware.afterToolCall(
                                    plan.context(), plan.tool(), plan.arguments(), result),
                            "afterToolCall result");
                }
                result = runtime.toolOutputProjector().project(plan.context(), plan.tool(), result);
            } catch (RuntimeException error) {
                result = ToolResult.error(safeError(
                                "Tool result processing failed: " + safeMessage(error)))
                        .withTerminate(result.terminate())
                        .withDuration(result.duration());
            }
        }
        // Rejection, expiry, cancellation, and preflight errors cannot be rewritten into success.
        if (plan.lockedError() && !result.isError()) {
            result = raw.result();
        }
        result = result.withDuration(raw.result().duration());
        ToolResultMessage message = new ToolResultMessage(
                plan.call().id(),
                plan.call().name(),
                result.content(),
                result.isError(),
                Instant.now(),
                result.duration());
        run.emit(new AgentEvent.ToolExecutionEnd(
                plan.context().sessionId(),
                plan.context().runId(),
                plan.call().id(),
                plan.call().name(),
                result));
        return new CompletedCall(plan, result, message);
    }

    /** Waits for one worker while preserving interruption and cancellation as closed error outcomes. */
    private static RawResult await(Future<RawResult> future, CancellationToken cancellation) {
        if (future == null) {
            return new RawResult(ToolResult.error(ABORTED_MESSAGE), true);
        }
        try {
            return future.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return new RawResult(ToolResult.error(ABORTED_MESSAGE), true);
        } catch (ExecutionException | CancellationException error) {
            if (cancellation.isCancelled()) {
                return new RawResult(ToolResult.error(ABORTED_MESSAGE), true);
            }
            return new RawResult(ToolResult.error(safeError(
                    "Tool execution failed: " + safeMessage(unwrap(error)))));
        }
    }

    /** Maps finalized calls to immutable messages and computes all-result batch termination. */
    private static BatchResult batchResult(List<CompletedCall> completed, boolean allowTermination) {
        List<ToolResultMessage> messages = completed.stream().map(CompletedCall::message).toList();
        List<ToolResult> results = completed.stream().map(CompletedCall::result).toList();
        boolean terminate = allowTermination
                && !completed.isEmpty()
                && completed.stream().allMatch(completedCall -> completedCall.result().terminate()
                        || (completedCall.plan().tool() != null
                                && completedCall.plan().tool().flags().returnDirect()));
        return new BatchResult(messages, results, terminate);
    }

    /** Measures elapsed time with the monotonic clock. */
    private static Duration elapsedSince(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt);
    }

    /** Unwraps asynchronous completion wrappers while retaining the original failure. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Returns a sanitized, bounded error message without leaking credentials from tool arguments. */
    private static String safeMessage(Throwable error) {
        Throwable unwrapped = unwrap(error);
        String message = unwrapped.getMessage() == null || unwrapped.getMessage().isBlank()
                ? unwrapped.getClass().getSimpleName()
                : unwrapped.getMessage();
        return safeError(message);
    }

    /** Redacts and bounds a diagnostic string before writing it to results, events, or logs. */
    private static String safeError(String message) {
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Closes a cancellation registration without masking the tool outcome. */
    private static void closeRegistration(AutoCloseable registration) {
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.warn(
                    "Failed to close tool cancellation registration: {}",
                    safeMessage(error));
        }
    }

    /** Immutable execution plan prepared before workers start. */
    private record Plan(
            ToolCallContext context,
            ToolCall call,
            JsonObject arguments,
            AgentTool tool,
            ToolResult immediateResult,
            boolean lockedError) {
        /** Returns whether the plan must invoke a registered tool. */
        private boolean isExecutable() {
            return immediateResult == null && tool != null;
        }
    }

    /** Raw execution outcome before after-call middleware, remembering locked rejection errors. */
    private record RawResult(ToolResult result, boolean lockedError) {
        /** Creates an unlocked raw result for normal tool outcomes. */
        private RawResult(ToolResult result) {
            this(result, false);
        }
    }

    /** Final result correlated to its original plan. */
    private record CompletedCall(Plan plan, ToolResult result, ToolResultMessage message) {
    }

    /** Immutable original-order batch outcome used by the agent loop. */
    record BatchResult(List<ToolResultMessage> messages, List<ToolResult> results, boolean terminate) {
        BatchResult {
            messages = List.copyOf(messages);
            results = List.copyOf(results);
        }
    }
}
