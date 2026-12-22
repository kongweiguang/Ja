/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.internal.NamedVirtualThreadFactory;

import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.DefaultToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified tool-batch executor operating directly on frozen {@link ToolIntent} records under
 * {@link ToolExecutionPolicy}, optional admission permits, and {@link ExecutionTraceBridge}.
 *
 * <p>Each invocation runs with an independent linked {@link CancellationTokenSource} and a single
 * {@link AtomicBoolean} completion gate so late results, progressive updates, and persistence
 * callbacks arriving after timeout or cancellation are deterministically dropped. On timeout or
 * mid-flight cancellation, read-only or {@code SAFE} tools settle as {@code FAILED}, while
 * side-effecting tools transition to {@code OUTCOME_UNKNOWN} for human reconciliation.
 *
 * @author kongweiguang
 */
public final class ToolBatchExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolBatchExecutor.class);
    private static final String ABORTED_MESSAGE = "Operation aborted";
    private static final int MAX_ERROR_CHARS = 4_096;

    private final ToolOutputProjector outputProjector;
    private final ApprovalPolicy approvalPolicy;
    private final List<AgentMiddleware> middlewares;
    private final ExecutionTraceBridge traceBridge;
    private final Function<CancellationToken, AutoCloseable> permitSupplier;
    private final Clock clock;

    /** Creates an executor with default output projection, approval policy, no-op trace, and UTC clock. */
    public ToolBatchExecutor() {
        this(
                new DefaultToolOutputProjector(),
                ApprovalPolicy.defaults(),
                List.of(),
                ExecutionTraceBridge.noop(),
                null,
                Clock.systemUTC());
    }

    /** Creates an executor with explicit projection, middleware, tracing, permits, and clock. */
    public ToolBatchExecutor(
            ToolOutputProjector outputProjector,
            ApprovalPolicy approvalPolicy,
            List<AgentMiddleware> middlewares,
            ExecutionTraceBridge traceBridge,
            Function<CancellationToken, AutoCloseable> permitSupplier,
            Clock clock) {
        this.outputProjector = Objects.requireNonNull(outputProjector, "outputProjector");
        this.approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        this.middlewares = List.copyOf(Objects.requireNonNull(middlewares, "middlewares"));
        this.traceBridge = traceBridge == null ? ExecutionTraceBridge.noop() : traceBridge;
        this.permitSupplier = permitSupplier == null ? token -> () -> {
            // Optional admission permit omitted.
        } : permitSupplier;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Executes eligible frozen intents under {@code policy} and returns all outcomes in exact
     * original assistant call order.
     *
     * @param runKey tenant-scoped run identity
     * @param intents frozen intents to execute or reuse
     * @param tools immutable tool catalog snapshot
     * @param policy execution timeout, concurrency mode, and replay limits
     * @param cancellation parent cooperative cancellation token
     * @param authorized whether caller authorization remains valid for {@code SAFE} crash replays
     * @param eventConsumer listener receiving milestone and live tool events
     * @param lifecycle listener recording durable {@code RUNNING} and outcome intent transitions
     * @return immutable original-order batch outcome
     */
    public BatchOutcome execute(
            RunKey runKey,
            List<ToolIntent> intents,
            ToolCatalog tools,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            boolean authorized,
            Consumer<AgentEvent> eventConsumer,
            IntentLifecycleListener lifecycle) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(intents, "intents");
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(cancellation, "cancellation");
        Consumer<AgentEvent> events = eventConsumer == null ? event -> {
            // Event observer omitted.
        } : eventConsumer;
        IntentLifecycleListener listener =
                lifecycle == null ? IntentLifecycleListener.noop() : lifecycle;
        List<ToolIntent> ordered = new ArrayList<>(intents);
        ordered.sort(Comparator.comparingInt(ToolIntent::callIndex));
        List<Plan> plans = new ArrayList<>(ordered.size());
        for (ToolIntent intent : ordered) {
            plans.add(buildPlan(intent, tools, policy, authorized));
        }
        boolean parallel = policy.mode() == ToolExecutionMode.PARALLEL
                && plans.stream()
                        .filter(Plan::isExecutable)
                        .allMatch(plan -> plan.tool().executionMode() == ToolExecutionMode.PARALLEL);
        List<CompletedCall> completed = parallel
                ? executeParallel(runKey, plans, policy, cancellation, events, listener)
                : executeSequential(runKey, plans, policy, cancellation, events, listener);
        completed.sort(Comparator.comparingInt(call -> call.updatedIntent().callIndex()));
        return toBatchOutcome(completed);
    }

    /**
     * Closes every visible tool call from a truncated, aborted, or errored assistant message
     * without dispatching any tool code.
     */
    public BatchOutcome failNotExecuted(
            RunKey runKey,
            AssistantMessage assistantMessage,
            String reason,
            Consumer<AgentEvent> eventConsumer) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(assistantMessage, "assistantMessage");
        Objects.requireNonNull(reason, "reason");
        Consumer<AgentEvent> events = eventConsumer == null ? event -> {
            // Event observer omitted.
        } : eventConsumer;
        Instant now = clock.instant();
        List<ToolCall> calls = assistantMessage.toolCalls();
        List<CompletedCall> completed = new ArrayList<>(calls.size());
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            String message = safeError("Tool call '" + call.name() + "': " + reason);
            ToolResult result = ToolResult.error(message);
            String executionKey = ToolBatchPreflight.computeExecutionKey(
                    runKey, "unexecuted", index, call.id());
            ToolIntent intent = new ToolIntent(
                    runKey,
                    "unexecuted",
                    index,
                    call.id(),
                    call.name(),
                    call.arguments(),
                    "unexecuted",
                    ReplayPolicy.NEVER,
                    executionKey,
                    ToolIntentState.CANCELLED,
                    0,
                    0L,
                    result,
                    "runtime",
                    message,
                    now);
            events.accept(new AgentEvent.ToolExecutionEnd(
                    runKey, call.id(), call.name(), executionKey, result));
            ToolResultMessage toolMessage = new ToolResultMessage(
                    call.id(), call.name(), result.content(), true, now, result.duration());
            completed.add(new CompletedCall(intent, null, result, toolMessage));
        }
        return toBatchOutcome(completed);
    }

    /** Classifies each intent as reusable, rejected, unknown, or eligible for dispatch. */
    private Plan buildPlan(
            ToolIntent intent,
            ToolCatalog tools,
            ToolExecutionPolicy policy,
            boolean authorized) {
        AgentTool tool = tools.find(intent.toolName()).orElse(null);
        ToolIntentState state = intent.state();
        if (state.isTerminal()) {
            ToolResult existing = intent.result() != null
                    ? intent.result()
                    : ToolResult.error("Tool intent closed without stored result");
            return Plan.alreadyResolved(intent, tool, existing);
        }
        if (state == ToolIntentState.OUTCOME_UNKNOWN) {
            return Plan.outcomeUnknown(
                    intent,
                    tool,
                    "Tool outcome is unknown; automatic replay is blocked");
        }
        if (tool == null) {
            ToolResult error = ToolResult.error(
                    safeError("Tool '" + intent.toolName() + "' is no longer registered"));
            return Plan.preflightRejected(intent, null, error, ToolIntentState.REJECTED);
        }
        String currentFingerprint = ToolBatchPreflight.computeToolFingerprint(tool, approvalPolicy);
        if (state == ToolIntentState.RUNNING) {
            boolean withinReplayBudget = intent.attempt() <= policy.maxReplayAttempts();
            if (withinReplayBudget
                    && intent.canSafeReplay(tool.flags().replayPolicy(), currentFingerprint, authorized)) {
                return Plan.executable(intent, tool, intent.attempt() + 1);
            }
            return Plan.outcomeUnknown(
                    intent,
                    tool,
                    "In-flight tool cannot satisfy SAFE replay guards; manual reconciliation required");
        }
        if (!Objects.equals(intent.toolFingerprint(), currentFingerprint)) {
            ToolResult error = ToolResult.error(
                    safeError("Tool definition changed since preflight; tool not executed"));
            return Plan.preflightRejected(intent, tool, error, ToolIntentState.REJECTED);
        }
        return Plan.executable(intent, tool, intent.attempt() + 1);
    }

    /** Executes parallel-safe calls bounded by {@link ToolExecutionPolicy#maxConcurrent()}. */
    private List<CompletedCall> executeParallel(
            RunKey runKey,
            List<Plan> plans,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        int maxConcurrent = Math.max(1, policy.maxConcurrent());
        Semaphore concurrencyGate = new Semaphore(maxConcurrent);
        int poolSize = Math.max(1, plans.size());
        TraceContext callerTrace = traceBridge.capture();
        try (ExecutorService executor = new ThreadPoolExecutor(
                0,
                poolSize,
                1L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new NamedVirtualThreadFactory("ja-tool-" + runKey.runId() + "-"))) {
            List<Future<CompletedCall>> futures = new ArrayList<>(plans.size());
            for (Plan plan : plans) {
                if (!plan.isExecutable()) {
                    futures.add(CompletableFuture.completedFuture(
                            finalizeNonExecuted(runKey, plan, events, lifecycle)));
                } else {
                    futures.add(executor.submit(() -> executeWithGate(
                            runKey, plan, policy, cancellation, callerTrace, concurrencyGate, events, lifecycle)));
                }
            }
            List<CompletedCall> completed = new ArrayList<>(plans.size());
            IntentFenceLostException fenceLost = null;
            for (int index = 0; index < plans.size(); index++) {
                Plan plan = plans.get(index);
                Future<CompletedCall> future = futures.get(index);
                if (fenceLost != null) {
                    future.cancel(true);
                    continue;
                }
                try {
                    completed.add(awaitFuture(runKey, plan, future, cancellation, events, lifecycle));
                } catch (IntentFenceLostException error) {
                    fenceLost = error;
                    for (int cancelIndex = index + 1; cancelIndex < futures.size(); cancelIndex++) {
                        futures.get(cancelIndex).cancel(true);
                    }
                }
            }
            if (fenceLost != null) {
                throw fenceLost;
            }
            return completed;
        }
    }

    /** Executes eligible intents sequentially while preserving original order for all rows. */
    private List<CompletedCall> executeSequential(
            RunKey runKey,
            List<Plan> plans,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        TraceContext callerTrace = traceBridge.capture();
        List<CompletedCall> completed = new ArrayList<>(plans.size());
        for (Plan plan : plans) {
            if (!plan.isExecutable()) {
                completed.add(finalizeNonExecuted(runKey, plan, events, lifecycle));
            } else {
                completed.add(executeExecutable(
                        runKey, plan, policy, cancellation, callerTrace, events, lifecycle));
            }
        }
        return completed;
    }

    /** Acquires the batch concurrency semaphore before running one parallel tool invocation. */
    private CompletedCall executeWithGate(
            RunKey runKey,
            Plan plan,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            TraceContext callerTrace,
            Semaphore concurrencyGate,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        try {
            concurrencyGate.acquire();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return closeWithoutExecution(runKey, plan, ABORTED_MESSAGE, events, lifecycle);
        }
        try {
            return executeExecutable(
                    runKey, plan, policy, cancellation, callerTrace, events, lifecycle);
        } finally {
            concurrencyGate.release();
        }
    }

    /** Finalizes reused, rejected, or already-unknown intents without running tool code. */
    private CompletedCall finalizeNonExecuted(
            RunKey runKey,
            Plan plan,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        ToolIntent intent = plan.intent();
        Instant now = clock.instant();
        if (plan.kind() == PlanKind.OUTCOME_UNKNOWN) {
            String reason = safeError(plan.unknownReason());
            ToolIntent updated = intent.state() == ToolIntentState.OUTCOME_UNKNOWN
                    ? intent
                    : withState(intent, ToolIntentState.OUTCOME_UNKNOWN, null, now);
            if (intent.state() != ToolIntentState.OUTCOME_UNKNOWN) {
                lifecycle.onOutcome(updated);
                events.accept(new AgentEvent.ToolOutcomeUnknown(
                        runKey,
                        updated.batchId(),
                        updated.callIndex(),
                        updated.toolCallId(),
                        updated.toolName(),
                        updated.executionKey(),
                        reason));
            }
            ToolResult placeholder = ToolResult.error(
                    JaErrorCode.RUN_OUTCOME_UNKNOWN.code() + ": " + reason);
            ToolResultMessage message = new ToolResultMessage(
                    updated.toolCallId(),
                    updated.toolName(),
                    placeholder.content(),
                    true,
                    now,
                    Duration.ZERO);
            return new CompletedCall(updated, plan.tool(), placeholder, message);
        }
        if (plan.kind() == PlanKind.PREFLIGHT_REJECTED) {
            ToolIntent updated = withState(intent, plan.targetErrorState(), plan.immediateResult(), now);
            lifecycle.onOutcome(updated);
            events.accept(new AgentEvent.ToolExecutionEnd(
                    runKey,
                    updated.toolCallId(),
                    updated.toolName(),
                    updated.executionKey(),
                    plan.immediateResult()));
            ToolResultMessage message = new ToolResultMessage(
                    updated.toolCallId(),
                    updated.toolName(),
                    plan.immediateResult().content(),
                    plan.immediateResult().isError(),
                    now,
                    plan.immediateResult().duration());
            return new CompletedCall(updated, plan.tool(), plan.immediateResult(), message);
        }
        ToolResult existing = plan.immediateResult();
        ToolResultMessage message = new ToolResultMessage(
                intent.toolCallId(),
                intent.toolName(),
                existing.content(),
                existing.isError(),
                now,
                existing.duration());
        return new CompletedCall(intent, plan.tool(), existing, message);
    }

    /** Closes an executable intent that was cancelled before entering tool execution. */
    private CompletedCall closeWithoutExecution(
            RunKey runKey,
            Plan plan,
            String reason,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        Instant now = clock.instant();
        ToolResult error = ToolResult.error(safeError(reason));
        ToolIntent updated = withState(plan.intent(), ToolIntentState.CANCELLED, error, now);
        lifecycle.onOutcome(updated);
        events.accept(new AgentEvent.ToolExecutionEnd(
                runKey, updated.toolCallId(), updated.toolName(), updated.executionKey(), error));
        ToolResultMessage message = new ToolResultMessage(
                updated.toolCallId(),
                updated.toolName(),
                error.content(),
                true,
                now,
                Duration.ZERO);
        return new CompletedCall(updated, plan.tool(), error, message);
    }

    /**
     * Executes one eligible intent with linked cancellation, timeout gating, admission permit,
     * trace propagation, and safe-vs-unknown failure classification.
     */
    private CompletedCall executeExecutable(
            RunKey runKey,
            Plan plan,
            ToolExecutionPolicy policy,
            CancellationToken parentCancellation,
            TraceContext callerTrace,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        if (parentCancellation.isCancelled()) {
            return closeWithoutExecution(runKey, plan, ABORTED_MESSAGE, events, lifecycle);
        }
        AgentTool tool = plan.tool();
        ToolIntent intent = plan.intent();
        int nextAttempt = plan.nextAttempt();
        ToolIntent runningIntent = new ToolIntent(
                intent.run(),
                intent.batchId(),
                intent.callIndex(),
                intent.toolCallId(),
                intent.toolName(),
                intent.arguments(),
                intent.toolFingerprint(),
                intent.replayPolicy(),
                intent.executionKey(),
                ToolIntentState.RUNNING,
                nextAttempt,
                intent.generation(),
                null,
                null,
                null,
                clock.instant());
        lifecycle.onRunning(runningIntent, nextAttempt);

        long startedAt = System.nanoTime();
        Duration timeout = policy.timeout();
        AtomicBoolean finished = new AtomicBoolean();
        CompletableFuture<ToolResult> outcome = new CompletableFuture<>();
        CancellationTokenSource toolCancellation = new CancellationTokenSource();
        AutoCloseable parentRegistration = parentCancellation.onCancel(() -> {
            toolCancellation.cancel("Parent cancelled: " + parentCancellation.reason());
            outcome.completeExceptionally(JaException.cancelled(parentCancellation.reason()));
        });
        ToolUpdateSink updates = partial -> publishUpdate(
                runKey, runningIntent, tool, toolCancellation, partial, finished, events);
        ToolCallContext callContext = new ToolCallContext(
                runKey.sessionKey(),
                runKey,
                runningIntent.toolCallId(),
                runningIntent.executionKey(),
                nextAttempt,
                toolCancellation,
                updates);

        events.accept(new AgentEvent.ToolExecutionStart(
                runKey,
                runningIntent.toolCallId(),
                runningIntent.toolName(),
                runningIntent.executionKey(),
                nextAttempt,
                runningIntent.arguments()));

        AtomicReference<AutoCloseable> permitRef = new AtomicReference<>();
        AtomicBoolean permitReleased = new AtomicBoolean();
        Runnable releasePermit = () -> {
            if (permitReleased.compareAndSet(false, true)) {
                closeQuietly(permitRef.getAndSet(null), "tool admission permit");
            }
        };
        try {
            // Dispatch tool invocation onto a dedicated virtual thread so even a synchronously
            // blocking tool.execute(...) call cannot delay timeout enforcement or cancellation.
            Thread.ofVirtual()
                    .name("ja-tool-invoke-" + runningIntent.toolCallId())
                    .start(() -> {
                        if (finished.get() || toolCancellation.isCancelled()) {
                            return;
                        }
                        try {
                            AutoCloseable acquired = permitSupplier.apply(toolCancellation);
                            permitRef.set(acquired);
                            if (finished.get() || toolCancellation.isCancelled()) {
                                releasePermit.run();
                                return;
                            }
                            CompletionStage<ToolResult> stage;
                            try (TraceScope ignored = traceBridge.activate(callerTrace)) {
                                stage = tool.execute(
                                        callContext,
                                        runningIntent.arguments(),
                                        toolCancellation,
                                        updates);
                            }
                            if (stage == null) {
                                releasePermit.run();
                                if (!finished.get()) {
                                    outcome.completeExceptionally(JaException.internalError(
                                            "Tool returned a null CompletionStage", null));
                                }
                                return;
                            }
                            stage.whenComplete((result, error) -> {
                                releasePermit.run();
                                if (finished.get()) {
                                    return;
                                }
                                if (error != null) {
                                    outcome.completeExceptionally(unwrap(error));
                                } else if (result == null) {
                                    outcome.completeExceptionally(JaException.internalError(
                                            "Tool returned a null result", null));
                                } else {
                                    outcome.complete(result);
                                }
                            });
                        } catch (Throwable error) {
                            releasePermit.run();
                            if (!finished.get()) {
                                outcome.completeExceptionally(unwrap(error));
                            }
                        }
                    });
            ToolResult rawResult = outcome
                    .orTimeout(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS)
                    .join();
            if (!finished.compareAndSet(false, true)) {
                return lateDroppedPlaceholder(runningIntent, tool, clock.instant());
            }
            Duration duration = elapsedSince(startedAt);
            return finalizeCompletedTool(
                    runKey,
                    runningIntent,
                    tool,
                    callContext,
                    rawResult.withDuration(duration),
                    events,
                    lifecycle);
        } catch (Throwable error) {
            Throwable cause = unwrap(error);
            if (cause instanceof TimeoutException) {
                toolCancellation.cancel("Tool timed out after " + timeout);
            }
            if (!finished.compareAndSet(false, true)) {
                return lateDroppedPlaceholder(runningIntent, tool, clock.instant());
            }
            Duration duration = elapsedSince(startedAt);
            if (cause instanceof TimeoutException) {
                return handleTimeout(
                        runKey, runningIntent, tool, timeout, duration, events, lifecycle);
            }
            if (cause instanceof ToolOutcomeUnknownException) {
                return markOutcomeUnknown(
                        runKey,
                        runningIntent,
                        tool,
                        safeMessage(cause),
                        duration,
                        clock.instant(),
                        events,
                        lifecycle);
            }
            if (parentCancellation.isCancelled() || cause instanceof CancellationException) {
                return handleCancellation(
                        runKey, runningIntent, tool, duration, events, lifecycle);
            }
            ToolResult errorResult = ToolResult.error(safeError(
                            "Tool execution failed: " + safeMessage(cause)))
                    .withDuration(duration);
            return finalizeCompletedTool(
                    runKey, runningIntent, tool, callContext, errorResult, events, lifecycle);
        } finally {
            finished.set(true);
            closeQuietly(parentRegistration, "parent cancellation registration");
            releasePermit.run();
            toolCancellation.close();
        }
    }

    /**
     * Classifies a tool timeout: read-only or {@code SAFE} tools settle as {@code FAILED} with
     * {@code TOOL_TIMEOUT}; side-effecting tools become {@code OUTCOME_UNKNOWN}.
     */
    private CompletedCall handleTimeout(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            Duration timeout,
            Duration duration,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        Instant now = clock.instant();
        String message = JaErrorCode.TOOL_TIMEOUT.code()
                + ": Tool '" + runningIntent.toolName() + "' timed out after " + timeout;
        if (isSafeSideEffect(tool)) {
            ToolResult failedResult = ToolResult.error(safeError(message)).withDuration(duration);
            ToolIntent failedIntent = withState(runningIntent, ToolIntentState.FAILED, failedResult, now);
            lifecycle.onOutcome(failedIntent);
            events.accept(new AgentEvent.ToolExecutionEnd(
                    runKey,
                    failedIntent.toolCallId(),
                    failedIntent.toolName(),
                    failedIntent.executionKey(),
                    failedResult));
            ToolResultMessage toolMessage = new ToolResultMessage(
                    failedIntent.toolCallId(),
                    failedIntent.toolName(),
                    failedResult.content(),
                    true,
                    now,
                    duration);
            return new CompletedCall(failedIntent, tool, failedResult, toolMessage);
        }
        return markOutcomeUnknown(
                runKey, runningIntent, tool, message, duration, now, events, lifecycle);
    }

    /** Classifies mid-flight cancellation using the same safe-vs-unknown side-effect boundary. */
    private CompletedCall handleCancellation(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            Duration duration,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        Instant now = clock.instant();
        if (isSafeSideEffect(tool)) {
            ToolResult failedResult = ToolResult.error(ABORTED_MESSAGE).withDuration(duration);
            ToolIntent failedIntent = withState(runningIntent, ToolIntentState.FAILED, failedResult, now);
            lifecycle.onOutcome(failedIntent);
            events.accept(new AgentEvent.ToolExecutionEnd(
                    runKey,
                    failedIntent.toolCallId(),
                    failedIntent.toolName(),
                    failedIntent.executionKey(),
                    failedResult));
            ToolResultMessage toolMessage = new ToolResultMessage(
                    failedIntent.toolCallId(),
                    failedIntent.toolName(),
                    failedResult.content(),
                    true,
                    now,
                    duration);
            return new CompletedCall(failedIntent, tool, failedResult, toolMessage);
        }
        return markOutcomeUnknown(
                runKey,
                runningIntent,
                tool,
                ABORTED_MESSAGE + "; the running tool outcome may be unknown",
                duration,
                now,
                events,
                lifecycle);
    }

    /** Transitions an in-flight intent to {@code OUTCOME_UNKNOWN} and emits the milestone event. */
    private static CompletedCall markOutcomeUnknown(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            String reason,
            Duration duration,
            Instant now,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        String safeReason = safeError(reason);
        ToolIntent unknownIntent = withState(runningIntent, ToolIntentState.OUTCOME_UNKNOWN, null, now);
        lifecycle.onOutcome(unknownIntent);
        events.accept(new AgentEvent.ToolOutcomeUnknown(
                runKey,
                unknownIntent.batchId(),
                unknownIntent.callIndex(),
                unknownIntent.toolCallId(),
                unknownIntent.toolName(),
                unknownIntent.executionKey(),
                safeReason));
        ToolResult placeholder = ToolResult.error(
                JaErrorCode.RUN_OUTCOME_UNKNOWN.code() + ": " + safeReason).withDuration(duration);
        ToolResultMessage toolMessage = new ToolResultMessage(
                unknownIntent.toolCallId(),
                unknownIntent.toolName(),
                placeholder.content(),
                true,
                now,
                duration);
        return new CompletedCall(unknownIntent, tool, placeholder, toolMessage);
    }

    /** Applies post-call middleware and output projection, then records and emits the outcome. */
    private CompletedCall finalizeCompletedTool(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            ToolCallContext callContext,
            ToolResult rawResult,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        ToolResult result = rawResult;
        try {
            for (AgentMiddleware middleware : middlewares) {
                result = Objects.requireNonNull(
                        middleware.afterToolCall(callContext, tool, runningIntent.arguments(), result),
                        "afterToolCall result");
            }
            result = outputProjector.project(callContext, tool, result);
        } catch (RuntimeException error) {
            result = ToolResult.error(safeError(
                            "Tool result processing failed: " + safeMessage(error)))
                    .withTerminate(result.terminate())
                    .withDuration(rawResult.duration());
        }
        result = result.withDuration(rawResult.duration());
        Instant now = clock.instant();
        ToolIntentState terminalState =
                result.isError() ? ToolIntentState.FAILED : ToolIntentState.SUCCEEDED;
        ToolIntent completedIntent = withState(runningIntent, terminalState, result, now);
        lifecycle.onOutcome(completedIntent);
        events.accept(new AgentEvent.ToolExecutionEnd(
                runKey,
                completedIntent.toolCallId(),
                completedIntent.toolName(),
                completedIntent.executionKey(),
                result));
        ToolResultMessage message = new ToolResultMessage(
                completedIntent.toolCallId(),
                completedIntent.toolName(),
                result.content(),
                result.isError(),
                now,
                result.duration());
        return new CompletedCall(completedIntent, tool, result, message);
    }

    /** Publishes projected live updates only while the invocation has not finished or timed out. */
    private void publishUpdate(
            RunKey runKey,
            ToolIntent intent,
            AgentTool tool,
            CancellationToken cancellation,
            ToolResult partial,
            AtomicBoolean finished,
            Consumer<AgentEvent> events) {
        if (partial == null || finished.get()) {
            return;
        }
        try {
            ToolCallContext context = new ToolCallContext(
                    runKey.sessionKey(),
                    runKey,
                    intent.toolCallId(),
                    intent.executionKey(),
                    intent.attempt(),
                    cancellation,
                    ToolUpdateSink.noop());
            ToolResult projected = outputProjector.project(context, tool, partial);
            if (!finished.get()) {
                events.accept(new AgentEvent.ToolExecutionUpdate(
                        runKey, intent.toolCallId(), intent.toolName(), projected));
            }
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Tool update projection failed for {}: {}",
                    intent.toolName(),
                    safeMessage(error));
        }
    }

    /** Awaits one parallel future while converting unexpected worker failures into closed outcomes. */
    private CompletedCall awaitFuture(
            RunKey runKey,
            Plan plan,
            Future<CompletedCall> future,
            CancellationToken cancellation,
            Consumer<AgentEvent> events,
            IntentLifecycleListener lifecycle) {
        try {
            return future.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return closeWithoutExecution(runKey, plan, ABORTED_MESSAGE, events, lifecycle);
        } catch (ExecutionException | CancellationException error) {
            Throwable cause = unwrap(error);
            if (cause instanceof IntentFenceLostException fenceLost) {
                throw fenceLost;
            }
            if (cancellation.isCancelled()) {
                return closeWithoutExecution(runKey, plan, ABORTED_MESSAGE, events, lifecycle);
            }
            ToolResult failed = ToolResult.error(
                    safeError("Tool execution failed: " + safeMessage(cause)));
            Instant now = clock.instant();
            ToolIntent updated = withState(plan.intent(), ToolIntentState.FAILED, failed, now);
            lifecycle.onOutcome(updated);
            events.accept(new AgentEvent.ToolExecutionEnd(
                    runKey, updated.toolCallId(), updated.toolName(), updated.executionKey(), failed));
            ToolResultMessage message = new ToolResultMessage(
                    updated.toolCallId(), updated.toolName(), failed.content(), true, now, Duration.ZERO);
            return new CompletedCall(updated, plan.tool(), failed, message);
        }
    }

    /** Assembles the immutable original-order batch outcome and computes termination hints. */
    private static BatchOutcome toBatchOutcome(List<CompletedCall> completed) {
        List<ToolResultMessage> messages = completed.stream().map(CompletedCall::message).toList();
        List<ToolIntent> intents = completed.stream().map(CompletedCall::updatedIntent).toList();
        List<ToolResult> results = completed.stream().map(CompletedCall::result).toList();
        boolean hasOutcomeUnknown =
                intents.stream().anyMatch(intent -> intent.state() == ToolIntentState.OUTCOME_UNKNOWN);
        boolean terminate = !hasOutcomeUnknown
                && !completed.isEmpty()
                && completed.stream().allMatch(call -> call.result().terminate()
                        || (call.tool() != null && call.tool().flags().returnDirect()));
        return new BatchOutcome(messages, intents, results, terminate, hasOutcomeUnknown);
    }

    /** Returns whether a tool may settle as {@code FAILED} on timeout/cancel without unknown risk. */
    private static boolean isSafeSideEffect(AgentTool tool) {
        return tool.flags().readOnly() || tool.flags().replayPolicy() == ReplayPolicy.SAFE;
    }

    /** Copies an intent into a validated target state while preserving identity and execution key. */
    private static ToolIntent withState(
            ToolIntent intent, ToolIntentState targetState, ToolResult result, Instant updatedAt) {
        ToolIntentState validated = intent.state().transitionTo(targetState);
        return new ToolIntent(
                intent.run(),
                intent.batchId(),
                intent.callIndex(),
                intent.toolCallId(),
                intent.toolName(),
                intent.arguments(),
                intent.toolFingerprint(),
                intent.replayPolicy(),
                intent.executionKey(),
                validated,
                intent.attempt(),
                intent.generation(),
                result,
                intent.resolutionActor(),
                intent.resolutionReason(),
                updatedAt);
    }

    /** Unreachable placeholder guarding against duplicate completion after timeout gate wins. */
    private static CompletedCall lateDroppedPlaceholder(
            ToolIntent intent, AgentTool tool, Instant now) {
        ToolResult result = ToolResult.error("Late tool result discarded after completion gate");
        ToolResultMessage message = new ToolResultMessage(
                intent.toolCallId(), intent.toolName(), result.content(), true, now, Duration.ZERO);
        return new CompletedCall(intent, tool, result, message);
    }

    /** Measures elapsed duration on the monotonic clock. */
    private static Duration elapsedSince(long startedAt) {
        return Duration.ofNanos(Math.max(0L, System.nanoTime() - startedAt));
    }

    /** Unwraps asynchronous completion wrappers to expose the root failure cause. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Extracts a sanitized bounded error description. */
    private static String safeMessage(Throwable error) {
        Throwable unwrapped = unwrap(error);
        String message = unwrapped.getMessage() == null || unwrapped.getMessage().isBlank()
                ? unwrapped.getClass().getSimpleName()
                : unwrapped.getMessage();
        return safeError(message);
    }

    /** Redacts and truncates diagnostic text before emission or persistence. */
    private static String safeError(String message) {
        return SensitiveDataSanitizer.sanitizeDiagnostic(message, MAX_ERROR_CHARS);
    }

    /** Closes optional handles without masking primary tool outcomes. */
    private static void closeQuietly(AutoCloseable closeable, String label) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close {}: {}", label, safeMessage(error));
        }
    }

    /**
     * Durable intent-lifecycle callback hook allowing {@code RunEngine} to persist
     * {@code RecordToolIntentRunning} and {@code CommitToolIntentResult} around execution.
     *
     * @author kongweiguang
     */
    public interface IntentLifecycleListener {
        /** Called immediately before dispatching an intent with side-effect ownership. */
        void onRunning(ToolIntent runningIntent, int attempt);

        /** Called once when an intent reaches a terminal result or {@code OUTCOME_UNKNOWN}. */
        void onOutcome(ToolIntent updatedIntent);

        /** Returns a shared no-op listener for non-durable execution or unit tests. */
        static IntentLifecycleListener noop() {
            return NoopIntentLifecycleListener.INSTANCE;
        }
    }

    /**
     * Signals that the owning worker lost its execution fence before dispatching a tool effect.
     *
     * <p>{@code ToolBatchExecutor} lets this escape without invoking {@code tool.execute(...)} or
     * converting it into a normal tool error so {@code RunEngine} exits the segment cleanly.
     */
    public static final class IntentFenceLostException extends RuntimeException {
        /** Creates a fence-loss signal with diagnostic context. */
        public IntentFenceLostException(String message) {
            super(message);
        }

        /** Creates a fence-loss signal preserving the underlying storage conflict. */
        public IntentFenceLostException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Shared no-op lifecycle listener. */
    private enum NoopIntentLifecycleListener implements IntentLifecycleListener {
        INSTANCE;

        @Override
        public void onRunning(ToolIntent runningIntent, int attempt) {
            // Intentionally no-op.
        }

        @Override
        public void onOutcome(ToolIntent updatedIntent) {
            // Intentionally no-op.
        }
    }

    /**
     * Immutable original-order outcome of executing one tool batch.
     *
     * @param messages model-facing result messages in original assistant order
     * @param intents updated tool intents in original assistant order
     * @param results finalized projected tool results in original assistant order
     * @param terminate whether all calls requested termination or {@code returnDirect}
     * @param hasOutcomeUnknown whether any intent ended in {@link ToolIntentState#OUTCOME_UNKNOWN}
     */
    public record BatchOutcome(
            List<ToolResultMessage> messages,
            List<ToolIntent> intents,
            List<ToolResult> results,
            boolean terminate,
            boolean hasOutcomeUnknown) {
        /** Freezes all returned collections defensively. */
        public BatchOutcome {
            messages = List.copyOf(Objects.requireNonNull(messages, "messages"));
            intents = List.copyOf(Objects.requireNonNull(intents, "intents"));
            results = List.copyOf(Objects.requireNonNull(results, "results"));
        }
    }

    /** Per-intent execution disposition computed before workers launch. */
    private enum PlanKind {
        EXECUTABLE,
        ALREADY_RESOLVED,
        PREFLIGHT_REJECTED,
        OUTCOME_UNKNOWN
    }

    /** Immutable per-intent dispatch plan. */
    private record Plan(
            PlanKind kind,
            ToolIntent intent,
            AgentTool tool,
            ToolResult immediateResult,
            ToolIntentState targetErrorState,
            String unknownReason,
            int nextAttempt) {
        private static Plan executable(ToolIntent intent, AgentTool tool, int nextAttempt) {
            return new Plan(PlanKind.EXECUTABLE, intent, tool, null, null, null, nextAttempt);
        }

        private static Plan alreadyResolved(ToolIntent intent, AgentTool tool, ToolResult result) {
            return new Plan(PlanKind.ALREADY_RESOLVED, intent, tool, result, null, null, intent.attempt());
        }

        private static Plan preflightRejected(
                ToolIntent intent, AgentTool tool, ToolResult error, ToolIntentState errorState) {
            return new Plan(
                    PlanKind.PREFLIGHT_REJECTED, intent, tool, error, errorState, null, intent.attempt());
        }

        private static Plan outcomeUnknown(ToolIntent intent, AgentTool tool, String reason) {
            return new Plan(PlanKind.OUTCOME_UNKNOWN, intent, tool, null, null, reason, intent.attempt());
        }

        private boolean isExecutable() {
            return kind == PlanKind.EXECUTABLE && tool != null;
        }
    }

    /** Correlated final outcome of one tool intent. */
    private record CompletedCall(
            ToolIntent updatedIntent,
            AgentTool tool,
            ToolResult result,
            ToolResultMessage message) {
    }
}
