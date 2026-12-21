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
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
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
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
                cancellation,
                run.depth(),
                false);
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
            AgentTool tool = runtime.tools().find(call.name()).orElse(null);
            plans.add(new Plan(
                    callContext, call, call.arguments(), tool, immediateResult, true, null, run.depth()));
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
            plans.add(planForPrepared(sessionKey, context, frozen, run.depth()));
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
        Map<String, ApprovalRequest> requestsById = indexRequests(batch);
        boolean policyMatches = Objects.equals(batch.policyRevision(), approvalPolicy.policyRevision());
        int subRunDepth = batch.continuation().subRunDepth();
        List<FrozenToolCall> ordered = new ArrayList<>(batch.calls());
        ordered.sort(Comparator.comparingInt(FrozenToolCall::callIndex));
        List<Plan> plans = new ArrayList<>(ordered.size());
        for (FrozenToolCall frozen : ordered) {
            try {
                plans.add(planForApproved(
                        batch.sessionKey(),
                        context,
                        frozen,
                        policyMatches,
                        resolutionsById,
                        requestsById,
                        subRunDepth));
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
        // P0-01: re-check the child allowlist before dispatch; per-call expiry is enforced again
        // inside the actual invocation worker immediately before ToolExecutionStart/tool.execute.
        plans = revalidateDispatchPlans(plans, requestsById, subRunDepth, clock.instant());
        List<CompletedCall> completed = executePlans(run, plans, cancellation, false);
        return batchResult(completed, true);
    }

    /** Builds one execution plan from a non-suspended preflight decision. */
    private Plan planForPrepared(
            SessionKey sessionKey, RunContext context, FrozenToolCall frozen, int subRunDepth) {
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
                    true,
                    null,
                    subRunDepth);
        }
        if (subRunDepth > 0
                && !runtime.isToolAllowedForDepth(call.name(), subRunDepth)) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    "Tool '" + call.name() + "' is not allowed for this sub-run");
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
        return new Plan(
                callContext,
                call,
                frozen.effectiveArguments(),
                tool,
                null,
                false,
                null,
                subRunDepth);
    }

    /** Builds one resume execution plan honoring policy revision, decisions, and tool freshness. */
    private Plan planForApproved(
            SessionKey sessionKey,
            RunContext context,
            FrozenToolCall frozen,
            boolean policyMatches,
            Map<String, ApprovalResolution> resolutionsById,
            Map<String, ApprovalRequest> requestsById,
            int subRunDepth) {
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
                    true,
                    null,
                    subRunDepth);
        }
        if (subRunDepth > 0
                && !runtime.isToolAllowedForDepth(call.name(), subRunDepth)) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    registeredTool,
                    "Tool '" + call.name() + "' is not allowed for this sub-run");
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
                            true,
                            null,
                            subRunDepth);
                }
                case EXPIRED -> rejectedPlan(
                        callContext,
                        call,
                        frozen.effectiveArguments(),
                        registeredTool,
                        "Tool call approval expired; tool not executed",
                        subRunDepth);
                case APPROVE -> planApprovedExecution(
                        callContext,
                        call,
                        frozen,
                        registeredTool,
                        requestsById.get(frozen.approvalId()),
                        subRunDepth);
            };
        }
        return planApprovedExecution(
                callContext, call, frozen, registeredTool, null, subRunDepth);
    }

    /**
     * Verifies tool freshness and frozen arguments before allowing resume execution and carries the
     * exact approval deadline into the executable plan for worker-level revalidation.
     */
    private Plan planApprovedExecution(
            ToolCallContext callContext,
            ToolCall call,
            FrozenToolCall frozen,
            AgentTool tool,
            ApprovalRequest approvalRequest,
            int subRunDepth) {
        if (tool == null) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    null,
                    "Tool is no longer registered; tool not executed",
                    subRunDepth);
        }
        String currentFingerprint = ToolBatchPreflight.computeToolFingerprint(tool);
        if (!Objects.equals(frozen.toolDefinitionFingerprint(), currentFingerprint)) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    "Tool definition changed since approval; tool not executed",
                    subRunDepth);
        }
        List<String> errors = validate(tool, frozen.effectiveArguments());
        if (!errors.isEmpty()) {
            return rejectedPlan(
                    callContext,
                    call,
                    frozen.effectiveArguments(),
                    tool,
                    "Tool arguments failed Schema validation: " + String.join("; ", errors),
                    subRunDepth);
        }
        Instant approvalExpiresAt = approvalRequest == null ? null : approvalRequest.expiresAt();
        return new Plan(
                callContext,
                call,
                frozen.effectiveArguments(),
                tool,
                null,
                false,
                approvalExpiresAt,
                subRunDepth);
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
        return rejectedPlan(context, call, arguments, tool, message, 0);
    }

    /** Creates an explicit locked error plan carrying the sub-run depth for dispatch guards. */
    private static Plan rejectedPlan(
            ToolCallContext context,
            ToolCall call,
            JsonObject arguments,
            AgentTool tool,
            String message,
            int subRunDepth) {
        return new Plan(
                context,
                call,
                arguments,
                tool,
                ToolResult.error(safeError(message)),
                true,
                null,
                subRunDepth);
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

    /** Indexes frozen approval requests by approval identity for expiry verification. */
    private static Map<String, ApprovalRequest> indexRequests(SuspendedToolBatch batch) {
        Map<String, ApprovalRequest> indexed = new LinkedHashMap<>();
        for (ApprovalRequest request : batch.approvals()) {
            indexed.put(request.approvalId(), request);
        }
        return indexed;
    }

    /**
     * Re-checks sub-run allowlist and approval expiry immediately before dispatch so a call cannot
     * execute on stale authorization even if planning happened slightly earlier.
     */
    private List<Plan> revalidateDispatchPlans(
            List<Plan> plans,
            Map<String, ApprovalRequest> requestsById,
            int subRunDepth,
            Instant dispatchNow) {
        List<Plan> guarded = new ArrayList<>(plans.size());
        for (Plan plan : plans) {
            if (!plan.isExecutable()) {
                guarded.add(plan);
                continue;
            }
            ToolCall call = plan.call();
            if (subRunDepth > 0 && !runtime.isToolAllowedForDepth(call.name(), subRunDepth)) {
                guarded.add(rejectedPlan(
                        plan.context(),
                        call,
                        plan.arguments(),
                        plan.tool(),
                        "Tool '" + call.name() + "' is not allowed for this sub-run",
                        subRunDepth));
                continue;
            }
            guarded.add(plan);
        }
        return guarded;
    }

    /** Finds the approval request matching one model tool-call identity. */
    private static ApprovalRequest findRequestByToolCall(
            Map<String, ApprovalRequest> requestsById, String toolCallId) {
        for (ApprovalRequest request : requestsById.values()) {
            if (Objects.equals(request.toolCallId(), toolCallId)) {
                return request;
            }
        }
        return null;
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
                    continue;
                }
                if (!cancellation.isCancelled()) {
                    toDispatch.add(plan);
                }
            }
            StartGate startGate = new StartGate();
            int dispatchIndex = 0;
            for (Plan plan : toDispatch) {
                // Execution-start is emitted inside the invocation worker only after all guards pass;
                // the gate preserves original assistant order across parallel workers.
                int startIndex = dispatchIndex++;
                try {
                    futures.put(
                            plan,
                            executor.submit(
                                    () -> executeRaw(run, plan, cancellation, startGate, startIndex)));
                } catch (RuntimeException error) {
                    startGate.skip(startIndex);
                    throw error;
                }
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
                raw = new RawResult(plan.immediateResult(), plan.lockedError());
            } else if (cancellation.isCancelled()) {
                raw = new RawResult(ToolResult.error(ABORTED_MESSAGE), true);
            } else {
                raw = executeRaw(run, plan, cancellation, null, -1);
            }
            completed.add(finalize(run, plan, raw));
        }
        return completed;
    }

    /** Publishes one execution-start boundary only when a call is actually dispatched. */
    private static void emitStart(DefaultAgentRun run, Plan plan) {
        run.emit(new AgentEvent.ToolExecutionStart(
                plan.context().sessionId(),
                plan.context().runId(),
                plan.call().id(),
                plan.call().name(),
                plan.arguments()));
    }

    /** Executes one tool and races its asynchronous result against explicit cooperative cancellation. */
    private RawResult executeRaw(
            DefaultAgentRun run,
            Plan plan,
            CancellationToken cancellation,
            StartGate startGate,
            int startIndex) {
        long startedAt = System.nanoTime();
        AtomicBoolean terminated = new AtomicBoolean();
        AtomicBoolean lockedError = new AtomicBoolean(plan.lockedError());
        CompletableFuture<ToolResult> outcome = new CompletableFuture<>();
        ToolUpdateSink updates = partial -> publishUpdate(run, plan, partial, terminated);
        AutoCloseable registration = cancellation.onCancel(() -> {
            terminated.set(true);
            outcome.completeExceptionally(JaException.cancelled(cancellation.reason()));
        });
        try {
            cancellation.throwIfCancelled();
            runtime.toolExecutor().execute(() -> invokeTool(
                    run,
                    plan,
                    cancellation,
                    updates,
                    outcome,
                    terminated,
                    lockedError,
                    startGate,
                    startIndex));
            ToolResult result = outcome.join();
            return new RawResult(result.withDuration(elapsedSince(startedAt)), lockedError.get());
        } catch (Throwable error) {
            skipStart(startGate, startIndex);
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
     *
     * <p>All authorization and timing guards run here, in the actual invocation worker, after any
     * queueing delay and immediately before emitting {@code ToolExecutionStart} or calling
     * {@code tool.execute}. A rejected or expired call produces a locked error with zero execution
     * and no start event while the original human decision remains preserved for audit.
     */
    private void invokeTool(
            DefaultAgentRun run,
            Plan plan,
            CancellationToken cancellation,
            ToolUpdateSink updates,
            CompletableFuture<ToolResult> outcome,
            AtomicBoolean terminated,
            AtomicBoolean lockedError,
            StartGate startGate,
            int startIndex) {
        if (terminated.get()) {
            skipStart(startGate, startIndex);
            return;
        }
        if (!invocationAllowed(plan, cancellation, outcome, terminated, lockedError)) {
            skipStart(startGate, startIndex);
            return;
        }
        if (startGate == null) {
            emitStart(run, plan);
        } else {
            AtomicBoolean rejectedAtStart = new AtomicBoolean();
            startGate.emit(
                    startIndex,
                    () -> {
                        // Recheck after any ordered-start wait so the guard is immediately before
                        // ToolExecutionStart and tool.execute, never before a queueing delay.
                        if (!invocationAllowed(
                                plan, cancellation, outcome, terminated, lockedError)) {
                            rejectedAtStart.set(true);
                            return;
                        }
                        emitStart(run, plan);
                    });
            if (rejectedAtStart.get()) {
                return;
            }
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

    /**
     * Checks cancellation, child allowlist, and per-call approval expiry, completing a locked error
     * outcome without execution-start when any guard fails.
     */
    private boolean invocationAllowed(
            Plan plan,
            CancellationToken cancellation,
            CompletableFuture<ToolResult> outcome,
            AtomicBoolean terminated,
            AtomicBoolean lockedError) {
        if (terminated.get()) {
            return false;
        }
        if (cancellation.isCancelled()) {
            terminated.set(true);
            lockedError.set(true);
            outcome.completeExceptionally(JaException.cancelled(cancellation.reason()));
            return false;
        }
        if (plan.subRunDepth() > 0
                && !runtime.isToolAllowedForDepth(plan.call().name(), plan.subRunDepth())) {
            terminated.set(true);
            lockedError.set(true);
            outcome.complete(ToolResult.error(safeError(
                    "Tool '" + plan.call().name() + "' is not allowed for this sub-run")));
            return false;
        }
        Instant approvalExpiresAt = plan.approvalExpiresAt();
        if (approvalExpiresAt != null && !clock.instant().isBefore(approvalExpiresAt)) {
            terminated.set(true);
            lockedError.set(true);
            outcome.complete(ToolResult.error(safeError("Approval expired before execution")));
            return false;
        }
        return true;
    }

    /** Skips one ordered start slot when its worker is rejected before execution-start. */
    private static void skipStart(StartGate startGate, int startIndex) {
        if (startGate != null && startIndex >= 0) {
            startGate.skip(startIndex);
        }
    }

    /**
     * Serializes parallel execution-start publication in original assistant order while each worker
     * still performs cancellation, allowlist, and expiry checks inside its own invocation worker.
     */
    private static final class StartGate {
        private final Object monitor = new Object();
        private final Set<Integer> completed = new HashSet<>();
        private int next;

        /** Emits one start event only when all earlier dispatch slots have completed or skipped. */
        void emit(int index, Runnable emission) {
            synchronized (monitor) {
                boolean interrupted = false;
                while (index != next) {
                    try {
                        monitor.wait();
                    } catch (InterruptedException error) {
                        interrupted = true;
                        break;
                    }
                }
                if (index == next) {
                    emission.run();
                }
                completed.add(index);
                advanceLocked();
                monitor.notifyAll();
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        /** Marks one dispatch slot complete without emitting a start event. */
        void skip(int index) {
            synchronized (monitor) {
                if (index < next) {
                    return;
                }
                completed.add(index);
                advanceLocked();
                monitor.notifyAll();
            }
        }

        /** Advances past consecutive completed slots. */
        private void advanceLocked() {
            while (completed.remove(next)) {
                next++;
            }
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
        boolean lockedError = plan.lockedError() || raw.lockedError();
        if (lockedError && !result.isError()) {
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
            boolean lockedError,
            Instant approvalExpiresAt,
            int subRunDepth) {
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
