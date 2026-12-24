/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.internal.NamedVirtualThreadFactory;

import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.DefaultToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionMode;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolOrigin;
import io.github.kongweiguang.ja.agent.tool.ToolOutcomeUnknownException;
import io.github.kongweiguang.ja.agent.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolResultProjections;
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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified tool-batch executor operating directly on frozen {@link ToolIntent} records under
 * {@link ToolExecutionPolicy}, optional admission permits, and {@link ExecutionTraceBridge}.
 *
 * <p>Each invocation runs with an independent linked {@link CancellationTokenSource} and a single
 * {@link AtomicInteger} execution gate so invocation admission is mutually exclusive with timeout
 * closure. On timeout or mid-flight cancellation, read-only or {@code SAFE} tools settle as
 * mid-flight cancellation, read-only or {@code SAFE} tools settle as {@code FAILED}, while
 * side-effecting tools transition to {@code OUTCOME_UNKNOWN} for human reconciliation.
 *
 * @author kongweiguang
 */
public final class ToolBatchExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolBatchExecutor.class);
    private static final String ABORTED_MESSAGE = "Operation aborted";
    private static final int MAX_ERROR_CHARS = 4_096;
    private static final int GATE_PENDING = 0;
    private static final int GATE_INVOKING = 1;
    private static final int GATE_CLOSED_BEFORE_INVOKE = 2;
    private static final int GATE_COMPLETED_AFTER_INVOKE = 3;

    private final ToolOutputProjector outputProjector;
    private final ApprovalPolicy approvalPolicy;
    private final List<AgentMiddleware> middlewares;
    private final ExecutionTraceBridge traceBridge;
    private final BiFunction<RunKey, CancellationToken, AutoCloseable> permitSupplier;
    private final DeadlineAwarePermitSupplier deadlineAwarePermitSupplier;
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
            BiFunction<RunKey, CancellationToken, AutoCloseable> permitSupplier,
            Clock clock) {
        this(outputProjector, approvalPolicy, middlewares, traceBridge, permitSupplier, clock, null);
    }

    /**
     * Creates an executor with an optional deadline-aware admission path while preserving the
     * legacy permit supplier for direct callers that do not pass a run deadline.
     */
    public ToolBatchExecutor(
            ToolOutputProjector outputProjector,
            ApprovalPolicy approvalPolicy,
            List<AgentMiddleware> middlewares,
            ExecutionTraceBridge traceBridge,
            BiFunction<RunKey, CancellationToken, AutoCloseable> permitSupplier,
            Clock clock,
            DeadlineAwarePermitSupplier deadlineAwarePermitSupplier) {
        this.outputProjector = Objects.requireNonNull(outputProjector, "outputProjector");
        this.approvalPolicy = Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        this.middlewares = List.copyOf(Objects.requireNonNull(middlewares, "middlewares"));
        this.traceBridge = traceBridge == null ? ExecutionTraceBridge.noop() : traceBridge;
        this.permitSupplier = permitSupplier == null ? (runKey, token) -> () -> {
            // Optional admission permit omitted.
        } : permitSupplier;
        this.deadlineAwarePermitSupplier = deadlineAwarePermitSupplier;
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
        Consumer<AgentEvent> events = eventConsumer == null ? event -> {
            // Event observer omitted.
        } : eventConsumer;
        return execute(
                runKey,
                intents,
                tools,
                policy,
                cancellation,
                authorized,
                (event, ignoredCursor) -> events.accept(event),
                lifecycle);
    }

    /** Executes with a per-run approval policy and a simple event consumer. */
    public BatchOutcome execute(
            RunKey runKey,
            List<ToolIntent> intents,
            ToolCatalog tools,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            boolean authorized,
            Consumer<AgentEvent> eventConsumer,
            IntentLifecycleListener lifecycle,
            ApprovalPolicy effectiveApprovalPolicy) {
        Consumer<AgentEvent> events = eventConsumer == null ? event -> {
            // Event observer omitted.
        } : eventConsumer;
        return execute(
                runKey,
                intents,
                tools,
                policy,
                cancellation,
                authorized,
                (event, ignoredCursor) -> events.accept(event),
                lifecycle,
                Optional::empty,
                effectiveApprovalPolicy);
    }

    /**
     * Executes eligible frozen intents under {@code policy}, forwarding exact committed
     * {@code journalCursor} values alongside live milestone events, and returns all outcomes in
     * exact original assistant call order.
     *
     * @param runKey tenant-scoped run identity
     * @param intents frozen intents to execute or reuse
     * @param tools immutable tool catalog snapshot
     * @param policy execution timeout, concurrency mode, and replay limits
     * @param cancellation parent cooperative cancellation token
     * @param authorized whether caller authorization remains valid for {@code SAFE} crash replays
     * @param eventConsumer listener receiving live tool events and optional committed journal cursor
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
            BiConsumer<AgentEvent, Long> eventConsumer,
            IntentLifecycleListener lifecycle) {
        return execute(
                runKey,
                intents,
                tools,
                policy,
                cancellation,
                authorized,
                eventConsumer,
                lifecycle,
                Optional::empty);
    }

    /** Executes with a per-run approval policy and journal-cursor-aware events. */
    public BatchOutcome execute(
            RunKey runKey,
            List<ToolIntent> intents,
            ToolCatalog tools,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            boolean authorized,
            BiConsumer<AgentEvent, Long> eventConsumer,
            IntentLifecycleListener lifecycle,
            ApprovalPolicy effectiveApprovalPolicy) {
        return execute(
                runKey,
                intents,
                tools,
                policy,
                cancellation,
                authorized,
                eventConsumer,
                lifecycle,
                Optional::empty,
                effectiveApprovalPolicy);
    }

    /**
     * Executes eligible intents using the remaining run deadline to bound admission and invocation
     * waits; the legacy overload remains unbounded for standalone callers.
     *
     * @param runKey tenant-scoped run identity
     * @param intents frozen intents to execute or reuse
     * @param tools immutable tool catalog snapshot
     * @param policy execution timeout, concurrency mode, and replay limits
     * @param cancellation parent cooperative cancellation token
     * @param authorized whether caller authorization remains valid for {@code SAFE} crash replays
     * @param eventConsumer listener receiving live tool events and optional committed journal cursor
     * @param lifecycle listener recording durable {@code RUNNING} and outcome intent transitions
     * @param remainingDeadline supplier for remaining wall-clock or active-duration budget
     * @return immutable original-order batch outcome
     */
    public BatchOutcome execute(
            RunKey runKey,
            List<ToolIntent> intents,
            ToolCatalog tools,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            boolean authorized,
            BiConsumer<AgentEvent, Long> eventConsumer,
            IntentLifecycleListener lifecycle,
            Supplier<Optional<Duration>> remainingDeadline) {
        return execute(
                runKey,
                intents,
                tools,
                policy,
                cancellation,
                authorized,
                eventConsumer,
                lifecycle,
                remainingDeadline,
                approvalPolicy);
    }

    /**
     * Executes a batch with the exact per-run approval policy used during preflight.
     *
     * <p>Keeping this policy invocation-scoped prevents one profile's revision or timeout from
     * changing another profile's replay and fingerprint decisions on the shared executor.
     */
    public BatchOutcome execute(
            RunKey runKey,
            List<ToolIntent> intents,
            ToolCatalog tools,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            boolean authorized,
            BiConsumer<AgentEvent, Long> eventConsumer,
            IntentLifecycleListener lifecycle,
            Supplier<Optional<Duration>> remainingDeadline,
            ApprovalPolicy effectiveApprovalPolicy) {
        ApprovalPolicy approvalPolicy = effectiveApprovalPolicy == null
                ? this.approvalPolicy
                : effectiveApprovalPolicy;
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(intents, "intents");
        Objects.requireNonNull(tools, "tools");
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(cancellation, "cancellation");
        BiConsumer<AgentEvent, Long> events = eventConsumer == null ? (event, cursor) -> {
            // Event observer omitted.
        } : eventConsumer;
        IntentLifecycleListener listener =
                lifecycle == null ? IntentLifecycleListener.noop() : lifecycle;
        Supplier<Optional<Duration>> deadlineSupplier = remainingDeadline == null
                ? Optional::empty
                : remainingDeadline;
        List<ToolIntent> ordered = new ArrayList<>(intents);
        ordered.sort(Comparator.comparingInt(ToolIntent::callIndex));
        List<Plan> plans = new ArrayList<>(ordered.size());
        for (ToolIntent intent : ordered) {
            plans.add(buildPlan(intent, tools, policy, authorized, approvalPolicy));
        }
        boolean parallel = policy.mode() == ToolExecutionMode.PARALLEL
                && plans.stream()
                        .filter(Plan::isExecutable)
                        .allMatch(plan -> plan.tool().executionMode() == ToolExecutionMode.PARALLEL);
        List<CompletedCall> completed = parallel
                ? executeParallel(runKey, plans, policy, cancellation, events, listener, deadlineSupplier)
                : executeSequential(runKey, plans, policy, cancellation, events, listener, deadlineSupplier);
        completed.sort(Comparator.comparingInt(call -> call.updatedIntent().callIndex()));
        return toBatchOutcome(completed);
    }

    /**
     * Closes every visible tool call from a truncated, aborted, or errored assistant message
     * without dispatching any tool code or emitting live events.
     *
     * <p>Remains strictly side-effect-free so callers persist the returned intents and
     * {@code tool.execution_end} journal drafts inside the enclosing store commit before emitting
     * live events with their committed journal cursors.
     */
    public BatchOutcome failNotExecuted(
            RunKey runKey,
            AssistantMessage assistantMessage,
            String reason) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(assistantMessage, "assistantMessage");
        Objects.requireNonNull(reason, "reason");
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
                    now,
                    ToolOrigin.local());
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
            boolean authorized,
            ApprovalPolicy approvalPolicy) {
        AgentTool tool = tools.find(intent.toolName()).orElse(null);
        ToolIntentState state = intent.state();
        if (state.isTerminal()) {
            ToolResult existing = intent.effectiveProjectedResult() != null
                    ? intent.effectiveProjectedResult()
                    : ToolResult.error("Tool intent closed without stored result");
            return Plan.alreadyResolved(intent, tool, existing);
        }
        if (state == ToolIntentState.OUTCOME_UNKNOWN) {
            return Plan.outcomeUnknown(
                    intent,
                    tool,
                    "Tool outcome is unknown; automatic replay is blocked");
        }
        // Check RUNNING before tool presence so an in-flight tool missing from the catalog
        // settles safely as OUTCOME_UNKNOWN instead of triggering illegal RUNNING -> REJECTED.
        if (state == ToolIntentState.RUNNING) {
            if (tool == null) {
                return Plan.outcomeUnknown(
                        intent,
                        null,
                        "In-flight tool '" + intent.toolName()
                                + "' is no longer registered; manual reconciliation required");
            }
            String currentFingerprint = ToolBatchPreflight.computeToolFingerprint(tool, approvalPolicy);
            boolean originMatches = Objects.equals(intent.origin(), tool.origin());
            boolean withinReplayBudget = intent.attempt() <= policy.maxReplayAttempts();
            if (withinReplayBudget
                    && originMatches
                    && intent.canSafeReplay(tool.flags().replayPolicy(), currentFingerprint, authorized)) {
                return Plan.executable(intent, tool, intent.attempt() + 1);
            }
            return Plan.outcomeUnknown(
                    intent,
                    tool,
                    originMatches
                            ? "In-flight tool cannot satisfy SAFE replay guards; manual reconciliation required"
                            : "In-flight tool origin changed since preflight; manual reconciliation required");
        }
        if (tool == null) {
            ToolResult error = ToolResult.error(
                    safeError("Tool '" + intent.toolName() + "' is no longer registered"));
            return Plan.preflightRejected(intent, null, error, ToolIntentState.REJECTED);
        }
        String currentFingerprint = ToolBatchPreflight.computeToolFingerprint(tool, approvalPolicy);
        if (!Objects.equals(intent.origin(), tool.origin())
                || !Objects.equals(intent.toolFingerprint(), currentFingerprint)) {
            ToolResult error = ToolResult.error(
                    safeError("Tool definition or origin changed since preflight; tool not executed"));
            return Plan.preflightRejected(intent, tool, error, ToolIntentState.REJECTED);
        }
        return Plan.executable(intent, tool, intent.attempt() + 1);
    }

    /**
     * Executes parallel-safe calls bounded by {@link ToolExecutionPolicy#maxConcurrent()}, using the
     * run deadline for admission and invocation waits while preserving unknown outcomes.
     */
    private List<CompletedCall> executeParallel(
            RunKey runKey,
            List<Plan> plans,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle,
            Supplier<Optional<Duration>> remainingDeadline) {
        int maxConcurrent = Math.max(1, policy.maxConcurrent());
        Semaphore concurrencyGate = new Semaphore(maxConcurrent);
        int poolSize = Math.max(1, plans.size());
        TraceContext callerTrace = traceBridge.capture();
        AtomicBoolean batchAbortedByFence = new AtomicBoolean();
        CancellationTokenSource batchCancellation = new CancellationTokenSource();
        AutoCloseable parentReg = cancellation.onCancel(
                () -> batchCancellation.cancel(cancellation.reason()));
        try (ExecutorService executor = new ThreadPoolExecutor(
                0,
                poolSize,
                1L,
                TimeUnit.SECONDS,
                new SynchronousQueue<>(),
                new NamedVirtualThreadFactory("ja-tool-" + runKey.runId() + "-"))) {
            ExecutorCompletionService<CompletedCall> completionService =
                    new ExecutorCompletionService<>(executor);
            List<Future<CompletedCall>> futures = new ArrayList<>(plans.size());
            Map<Future<CompletedCall>, Plan> futurePlans = new IdentityHashMap<>(plans.size());
            for (Plan plan : plans) {
                Future<CompletedCall> future = !plan.isExecutable()
                        ? completionService.submit(() -> finalizeNonExecuted(runKey, plan, events, lifecycle))
                        : completionService.submit(() -> executeWithGate(
                                runKey,
                                plan,
                                policy,
                                batchCancellation,
                                batchAbortedByFence,
                                callerTrace,
                                concurrencyGate,
                                events,
                                lifecycle,
                                remainingDeadline));
                futures.add(future);
                futurePlans.put(future, plan);
            }
            List<CompletedCall> completed = new ArrayList<>(plans.size());
            RuntimeException fatalAbort = null;
            List<JaException> budgetExceededErrors = new ArrayList<>(0);
            for (int index = 0; index < plans.size(); index++) {
                Future<CompletedCall> future;
                try {
                    future = completionService.take();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    batchCancellation.cancel("Interrupted while awaiting parallel tool batch");
                    for (Future<CompletedCall> pending : futures) {
                        pending.cancel(true);
                    }
                    throw JaException.cancelled("Interrupted while awaiting parallel tool batch", error);
                }
                Plan plan = futurePlans.get(future);
                try {
                    completed.add(awaitFuture(
                            runKey, plan, future, batchCancellation, batchAbortedByFence, events, lifecycle));
                } catch (IntentFenceLostException | IntentPersistenceException | SessionConflictException error) {
                    fatalAbort = error;
                    batchAbortedByFence.set(true);
                    batchCancellation.cancel(abortReason(error));
                    for (Future<CompletedCall> pending : futures) {
                        pending.cancel(true);
                    }
                    break;
                } catch (JaException error) {
                    if (error.errorCode() != JaErrorCode.BUDGET_EXCEEDED) {
                        throw error;
                    }
                    if (budgetExceededErrors.isEmpty()) {
                        budgetExceededErrors.add(error);
                    }
                    completed.add(closeBeforeDispatch(
                            runKey, plan, error.getMessage(), false, events, lifecycle));
                }
            }
            if (fatalAbort != null) {
                throw fatalAbort;
            }
            if (!budgetExceededErrors.isEmpty()
                    && completed.stream().noneMatch(
                            call -> call.updatedIntent().state() == ToolIntentState.OUTCOME_UNKNOWN)) {
                throw budgetExceededErrors.getFirst();
            }
            return completed;
        } finally {
            closeQuietly(parentReg, "parent cancellation registration");
            batchCancellation.close();
        }
    }

    /** Executes eligible intents sequentially, checking the deadline before each dispatch. */
    private List<CompletedCall> executeSequential(
            RunKey runKey,
            List<Plan> plans,
            ToolExecutionPolicy policy,
            CancellationToken cancellation,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle,
            Supplier<Optional<Duration>> remainingDeadline) {
        TraceContext callerTrace = traceBridge.capture();
        AtomicBoolean batchAbortedByFence = new AtomicBoolean();
        List<CompletedCall> completed = new ArrayList<>(plans.size());
        for (int index = 0; index < plans.size(); index++) {
            Plan plan = plans.get(index);
            try {
                if (!plan.isExecutable()) {
                    completed.add(finalizeNonExecuted(runKey, plan, events, lifecycle));
                    continue;
                }
                requireRemainingDeadline(remainingDeadline);
                completed.add(executeExecutable(
                        runKey,
                        plan,
                        policy,
                        cancellation,
                        batchAbortedByFence,
                        callerTrace,
                        events,
                        lifecycle,
                        remainingDeadline));
            } catch (JaException error) {
                if (error.errorCode() != JaErrorCode.BUDGET_EXCEEDED) {
                    throw error;
                }
                for (int remainingIndex = index; remainingIndex < plans.size(); remainingIndex++) {
                    Plan remainingPlan = plans.get(remainingIndex);
                    if (remainingPlan.isExecutable()) {
                        completed.add(closeBeforeDispatch(
                                runKey,
                                remainingPlan,
                                error.getMessage(),
                                false,
                                events,
                                lifecycle));
                    } else {
                        completed.add(finalizeNonExecuted(runKey, remainingPlan, events, lifecycle));
                    }
                }
                if (completed.stream()
                        .noneMatch(call -> call.updatedIntent().state() == ToolIntentState.OUTCOME_UNKNOWN)) {
                    throw error;
                }
                return completed;
            }
        }
        return completed;
    }

    /** Acquires the batch concurrency semaphore within the remaining run deadline. */
    private CompletedCall executeWithGate(
            RunKey runKey,
            Plan plan,
            ToolExecutionPolicy policy,
            CancellationTokenSource batchCancellation,
            AtomicBoolean batchAbortedByFence,
            TraceContext callerTrace,
            Semaphore concurrencyGate,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle,
            Supplier<Optional<Duration>> remainingDeadline) {
        try {
            Optional<Duration> remaining = requireRemainingDeadline(remainingDeadline);
            if (remaining.isEmpty()) {
                concurrencyGate.acquire();
            } else if (!concurrencyGate.tryAcquire(timeoutNanos(remaining.get()), TimeUnit.NANOSECONDS)) {
                throw JaException.budgetExceeded("Run deadline exceeded waiting for tool batch admission");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            if (batchAbortedByFence.get()) {
                return lateDroppedPlaceholder(plan.intent(), plan.tool(), clock.instant());
            }
            return closeBeforeDispatch(runKey, plan, ABORTED_MESSAGE, true, events, lifecycle);
        }
        try {
            if (batchAbortedByFence.get()) {
                return lateDroppedPlaceholder(plan.intent(), plan.tool(), clock.instant());
            }
            return executeExecutable(
                    runKey,
                    plan,
                    policy,
                    batchCancellation,
                    batchAbortedByFence,
                    callerTrace,
                    events,
                    lifecycle,
                    remainingDeadline);
        } catch (IntentFenceLostException | IntentPersistenceException | SessionConflictException abort) {
            // Set the abort flag and cancel the shared batch token BEFORE releasing the
            // semaphore so queued sibling tasks wake up observing aborted state and never dispatch.
            batchAbortedByFence.set(true);
            batchCancellation.cancel(abortReason(abort));
            throw abort;
        } finally {
            concurrencyGate.release();
        }
    }

    /** Finalizes reused, rejected, or already-unknown intents without running tool code. */
    private CompletedCall finalizeNonExecuted(
            RunKey runKey,
            Plan plan,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        ToolIntent intent = plan.intent();
        Instant now = clock.instant();
        if (plan.kind() == PlanKind.OUTCOME_UNKNOWN) {
            String reason = safeError(plan.unknownReason());
            ToolIntent updated = intent.state() == ToolIntentState.OUTCOME_UNKNOWN
                    ? intent
                    : withState(intent, ToolIntentState.OUTCOME_UNKNOWN, null, now);
            if (intent.state() != ToolIntentState.OUTCOME_UNKNOWN) {
                emitOutcomeUnknown(events, lifecycle, runKey, updated, reason);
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
            ToolIntent updated = withState(
                    intent,
                    plan.targetErrorState(),
                    plan.immediateResult(),
                    plan.immediateResult(),
                    now);
            emitToolExecutionEnd(events, lifecycle, runKey, updated, plan.immediateResult());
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

    /** Closes an executable intent that failed admission or was cancelled before dispatch. */
    private CompletedCall closeBeforeDispatch(
            RunKey runKey,
            Plan plan,
            String reason,
            boolean cancelled,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        ToolIntent intent = plan.intent();
        if (intent.state() == ToolIntentState.RUNNING) {
            return cancelled
                    ? handleCancellation(runKey, intent, plan.tool(), Duration.ZERO, false, events, lifecycle)
                    : markOutcomeUnknown(
                            runKey, intent, plan.tool(), reason, Duration.ZERO, clock.instant(), events, lifecycle);
        }
        Instant now = clock.instant();
        ToolResult error = ToolResult.error(safeError(reason));
        ToolIntentState targetState = cancelled ? ToolIntentState.CANCELLED : ToolIntentState.FAILED;
        ToolIntent updated = withState(intent, targetState, error, error, now);
        emitToolExecutionEnd(events, lifecycle, runKey, updated, error);
        ToolResultMessage message = new ToolResultMessage(
                updated.toolCallId(),
                updated.toolName(),
                error.content(),
                true,
                now,
                Duration.ZERO);
        return new CompletedCall(updated, plan.tool(), error, message);
    }

    /** Reads the latest run deadline and rejects dispatch once it has expired. */
    private static Optional<Duration> requireRemainingDeadline(
            Supplier<Optional<Duration>> remainingDeadline) {
        Optional<Duration> remaining = readRemainingDeadline(remainingDeadline);
        if (remaining.isPresent()
                && (remaining.get().isZero() || remaining.get().isNegative())) {
            throw JaException.budgetExceeded("Run deadline exceeded before tool dispatch");
        }
        return remaining;
    }

    /** Treats an absent supplier result as no deadline for standalone executor callers. */
    private static Optional<Duration> readRemainingDeadline(
            Supplier<Optional<Duration>> remainingDeadline) {
        Optional<Duration> remaining = remainingDeadline.get();
        return remaining == null ? Optional.empty() : remaining;
    }

    /** Converts a positive timeout to nanoseconds without overflowing for an effectively unbounded cap. */
    private static long timeoutNanos(Duration timeout) {
        try {
            return Math.max(1L, timeout.toNanos());
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    /** Closes an executable intent that was cancelled before entering tool execution. */
    private CompletedCall closeWithoutExecution(
            RunKey runKey,
            Plan plan,
            String reason,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        return closeBeforeDispatch(runKey, plan, reason, true, events, lifecycle);
    }

    /**
     * Executes one eligible intent with linked cancellation, deadline-bounded admission and
     * invocation waits, and outcome persistence outside the timeout wait so store failures propagate.
     */
    private CompletedCall executeExecutable(
            RunKey runKey,
            Plan plan,
            ToolExecutionPolicy policy,
            CancellationToken parentCancellation,
            AtomicBoolean batchAbortedByFence,
            TraceContext callerTrace,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle,
            Supplier<Optional<Duration>> remainingDeadline) {
        if (parentCancellation.isCancelled()) {
            if (batchAbortedByFence.get()) {
                return lateDroppedPlaceholder(plan.intent(), plan.tool(), clock.instant());
            }
            return closeBeforeDispatch(runKey, plan, ABORTED_MESSAGE, true, events, lifecycle);
        }
        AgentTool tool = plan.tool();
        ToolIntent intent = plan.intent();
        Duration admissionWait = requireRemainingDeadline(remainingDeadline).orElse(null);
        int nextAttempt = plan.nextAttempt();
        CancellationTokenSource toolCancellation = new CancellationTokenSource();
        CompletableFuture<ToolResult> outcome = new CompletableFuture<>();
        CompletableFuture<Duration> invocationTimeoutReady = new CompletableFuture<>();
        AutoCloseable parentRegistration = parentCancellation.onCancel(() -> {
            toolCancellation.cancel("Parent cancelled: " + parentCancellation.reason());
            outcome.completeExceptionally(JaException.cancelled(parentCancellation.reason()));
            invocationTimeoutReady.completeExceptionally(JaException.cancelled(parentCancellation.reason()));
        });
        PermitHolder permitHolder = new PermitHolder();
        try {
            try {
                AutoCloseable acquired = deadlineAwarePermitSupplier == null
                        ? permitSupplier.apply(runKey, toolCancellation)
                        : deadlineAwarePermitSupplier.acquire(runKey, toolCancellation, admissionWait);
                if (!permitHolder.attach(acquired)) {
                    closeQuietly(acquired, "tool admission permit");
                }
            } catch (Throwable admissionError) {
                Throwable cause = unwrap(admissionError);
                if (batchAbortedByFence.get()) {
                    return lateDroppedPlaceholder(intent, tool, clock.instant());
                }
                if (cause instanceof JaException ja && ja.errorCode() == JaErrorCode.BUDGET_EXCEEDED) {
                    throw ja;
                }
                boolean cancelled = parentCancellation.isCancelled()
                        || cause instanceof CancellationException
                        || (cause instanceof JaException ja && ja.errorCode() == JaErrorCode.CANCELLED);
                String message = cancelled
                        ? ABORTED_MESSAGE
                        : "Tool admission rejected: " + safeMessage(cause);
                return closeBeforeDispatch(runKey, plan, message, cancelled, events, lifecycle);
            }
            if (parentCancellation.isCancelled() || batchAbortedByFence.get()) {
                if (batchAbortedByFence.get()) {
                    return lateDroppedPlaceholder(intent, tool, clock.instant());
                }
                return closeBeforeDispatch(runKey, plan, ABORTED_MESSAGE, true, events, lifecycle);
            }
            requireRemainingDeadline(remainingDeadline);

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
                    intent.resolutionActor(),
                    intent.resolutionReason(),
                    clock.instant(),
                    intent.origin());
            try {
                lifecycle.onRunning(runningIntent, nextAttempt);
            } catch (JaException error) {
                if (error.errorCode() == JaErrorCode.CANCELLED) {
                    String cancelReason = error.getMessage() == null || error.getMessage().isBlank()
                            ? ABORTED_MESSAGE
                            : error.getMessage();
                    return closeBeforeDispatch(runKey, plan, cancelReason, true, events, lifecycle);
                }
                throw error;
            }

            AtomicInteger executionGate = new AtomicInteger(GATE_PENDING);
            AtomicBoolean deadlineBoundTimeout = new AtomicBoolean();
            AtomicReference<Thread> invokeThread = new AtomicReference<>();
            ToolUpdateSink updates = partial -> publishUpdate(
                    runKey, runningIntent, tool, toolCancellation, partial, executionGate, events);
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
                    runningIntent.arguments()), null);

            long startedAt = System.nanoTime();
            Optional<Duration> remaining = readRemainingDeadline(remainingDeadline);
            if (remaining.isPresent()
                    && (remaining.get().isZero() || remaining.get().isNegative())) {
                return failBeforeInvocation(
                        runKey,
                        runningIntent,
                        tool,
                        JaErrorCode.BUDGET_EXCEEDED,
                        "Run deadline expired before tool invocation",
                        elapsedSince(startedAt),
                        events,
                        lifecycle);
            }
            Duration timeout = policy.timeout();
            if (remaining.isPresent() && remaining.get().compareTo(timeout) <= 0) {
                timeout = remaining.get();
                deadlineBoundTimeout.set(true);
            }
            Duration initialTimeout = timeout;
            AtomicReference<Duration> effectiveTimeout = new AtomicReference<>(initialTimeout);

            ToolResult rawResult = null;
            Throwable waitFailure = null;
            boolean closedBeforeInvoke = false;
            boolean wonGate = false;
            try {
                // Dispatch tool invocation onto a dedicated virtual thread so even a synchronously
                // blocking tool.execute(...) call cannot delay timeout enforcement or cancellation.
                Thread started = Thread.ofVirtual()
                        .name("ja-tool-invoke-" + runningIntent.toolCallId())
                        .start(() -> {
                            try (TraceScope ignored = traceBridge.activate(callerTrace)) {
                                if (toolCancellation.isCancelled() || isExecutionGateClosed(executionGate)) {
                                    invocationTimeoutReady.completeExceptionally(
                                            new CancellationException("Tool invocation cancelled before start"));
                                    return;
                                }
                                Optional<Duration> freshRemaining = readRemainingDeadline(remainingDeadline);
                                if (freshRemaining.isPresent()
                                        && (freshRemaining.get().isZero()
                                                || freshRemaining.get().isNegative())) {
                                    JaException expired = JaException.budgetExceeded(
                                            "Run deadline expired before tool invocation");
                                    invocationTimeoutReady.completeExceptionally(expired);
                                    outcome.completeExceptionally(expired);
                                    return;
                                }
                                Duration freshTimeout = policy.timeout();
                                if (freshRemaining.isPresent()
                                        && freshRemaining.get().compareTo(freshTimeout) <= 0) {
                                    freshTimeout = freshRemaining.get();
                                    deadlineBoundTimeout.set(true);
                                }
                                effectiveTimeout.set(freshTimeout);
                                invocationTimeoutReady.complete(freshTimeout);
                                requireRemainingDeadline(remainingDeadline);
                                if (toolCancellation.isCancelled()
                                        || !executionGate.compareAndSet(GATE_PENDING, GATE_INVOKING)) {
                                    return;
                                }
                                CompletionStage<ToolResult> stage = tool.execute(
                                        callContext,
                                        runningIntent.arguments(),
                                        toolCancellation,
                                        updates);
                                if (stage == null) {
                                    permitHolder.release();
                                    if (!isExecutionGateClosed(executionGate)) {
                                        outcome.completeExceptionally(JaException.internalError(
                                                "Tool returned a null CompletionStage", null));
                                    }
                                    return;
                                }
                                stage.whenComplete((result, error) -> {
                                    permitHolder.release();
                                    if (isExecutionGateClosed(executionGate)) {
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
                                permitHolder.release();
                                invocationTimeoutReady.completeExceptionally(unwrap(error));
                                if (!isExecutionGateClosed(executionGate)) {
                                    outcome.completeExceptionally(unwrap(error));
                                }
                            }
                        });
                invokeThread.set(started);
                Duration invocationTimeout = invocationTimeoutReady.get(
                        timeoutNanos(initialTimeout), TimeUnit.NANOSECONDS);
                rawResult = outcome.get(timeoutNanos(invocationTimeout), TimeUnit.NANOSECONDS);
                closedBeforeInvoke = executionGate.compareAndSet(
                        GATE_PENDING, GATE_CLOSED_BEFORE_INVOKE);
                wonGate = closedBeforeInvoke || executionGate.compareAndSet(
                        GATE_INVOKING, GATE_COMPLETED_AFTER_INVOKE);
            } catch (Throwable error) {
                waitFailure = unwrap(error);
                closedBeforeInvoke = executionGate.compareAndSet(
                        GATE_PENDING, GATE_CLOSED_BEFORE_INVOKE);
                wonGate = closedBeforeInvoke || executionGate.compareAndSet(
                        GATE_INVOKING, GATE_COMPLETED_AFTER_INVOKE);
                if (waitFailure instanceof TimeoutException) {
                    toolCancellation.cancel(deadlineBoundTimeout.get()
                            ? "Run budget deadline exceeded after " + effectiveTimeout.get()
                            : "Tool timed out after " + effectiveTimeout.get());
                } else if (waitFailure instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                    toolCancellation.cancel("Tool interrupted");
                }
            } finally {
                executionGate.compareAndSet(GATE_PENDING, GATE_CLOSED_BEFORE_INVOKE);
                executionGate.compareAndSet(GATE_INVOKING, GATE_COMPLETED_AFTER_INVOKE);
                permitHolder.release();
                if (waitFailure instanceof TimeoutException
                        || waitFailure instanceof InterruptedException
                        || parentCancellation.isCancelled()) {
                    Thread started = invokeThread.get();
                    if (started != null) {
                        started.interrupt();
                    }
                }
            }
            if (waitFailure instanceof IntentFenceLostException fenceLost) {
                batchAbortedByFence.set(true);
                throw fenceLost;
            }
            if (!wonGate || batchAbortedByFence.get()) {
                return lateDroppedPlaceholder(runningIntent, tool, clock.instant());
            }
            Duration duration = elapsedSince(startedAt);
            if (closedBeforeInvoke
                    && (waitFailure instanceof TimeoutException
                            || (waitFailure instanceof JaException ja
                                    && ja.errorCode() == JaErrorCode.BUDGET_EXCEEDED))) {
                JaErrorCode code = deadlineBoundTimeout.get()
                        || (waitFailure instanceof JaException)
                        ? JaErrorCode.BUDGET_EXCEEDED
                        : JaErrorCode.TOOL_TIMEOUT;
                return failBeforeInvocation(
                        runKey,
                        runningIntent,
                        tool,
                        code,
                        "Tool did not start before " + code.code() + " deadline",
                        duration,
                        events,
                        lifecycle);
            }
            if (waitFailure == null) {
                return finalizeCompletedTool(
                        runKey,
                        runningIntent,
                        tool,
                        callContext,
                        rawResult.withDuration(duration),
                        events,
                        lifecycle);
            }
            if (waitFailure instanceof TimeoutException) {
                return handleTimeout(
                        runKey,
                        runningIntent,
                        tool,
                        effectiveTimeout.get(),
                        duration,
                        deadlineBoundTimeout.get(),
                        events,
                        lifecycle);
            }
            if (waitFailure instanceof ToolOutcomeUnknownException) {
                return markOutcomeUnknown(
                        runKey,
                        runningIntent,
                        tool,
                        safeMessage(waitFailure),
                        duration,
                        clock.instant(),
                        events,
                        lifecycle);
            }
            if (parentCancellation.isCancelled()
                    || waitFailure instanceof CancellationException
                    || waitFailure instanceof InterruptedException) {
                return handleCancellation(
                        runKey, runningIntent, tool, duration, !closedBeforeInvoke, events, lifecycle);
            }
            ToolResult errorResult = ToolResult.error(safeError(
                            "Tool execution failed: " + safeMessage(waitFailure)))
                    .withDuration(duration);
            return finalizeCompletedTool(
                    runKey, runningIntent, tool, callContext, errorResult, events, lifecycle);
        } finally {
            closeQuietly(parentRegistration, "parent cancellation registration");
            permitHolder.release();
            toolCancellation.close();
        }
    }

    /** Records a failed intent when deadline or timeout prevents tool code from starting. */
    private CompletedCall failBeforeInvocation(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            JaErrorCode errorCode,
            String reason,
            Duration duration,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        Instant now = clock.instant();
        ToolResult failedResult = ToolResult.error(
                        errorCode.code() + ": " + safeError(reason))
                .withDuration(duration);
        ToolIntent failedIntent = withState(
                runningIntent, ToolIntentState.FAILED, failedResult, failedResult, now);
        emitToolExecutionEnd(events, lifecycle, runKey, failedIntent, failedResult);
        ToolResultMessage message = new ToolResultMessage(
                failedIntent.toolCallId(),
                failedIntent.toolName(),
                failedResult.content(),
                true,
                now,
                duration);
        return new CompletedCall(failedIntent, tool, failedResult, message);
    }

    /**
     * Classifies policy or run-budget timeouts: read-only or {@code SAFE} tools settle as
     * {@code FAILED}, while side-effecting tools become {@code OUTCOME_UNKNOWN}.
     */
    private CompletedCall handleTimeout(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            Duration timeout,
            Duration duration,
            boolean deadlineBoundTimeout,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        Instant now = clock.instant();
        JaErrorCode errorCode = deadlineBoundTimeout
                ? JaErrorCode.BUDGET_EXCEEDED
                : JaErrorCode.TOOL_TIMEOUT;
        String message = errorCode.code()
                + ": Tool '" + runningIntent.toolName() + "' timed out after " + timeout;
        if (isSafeSideEffect(tool)) {
            ToolResult failedResult = ToolResult.error(safeError(message)).withDuration(duration);
            ToolIntent failedIntent = withState(
                    runningIntent, ToolIntentState.FAILED, failedResult, failedResult, now);
            emitToolExecutionEnd(events, lifecycle, runKey, failedIntent, failedResult);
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

    /** Supplies a permit acquisition path that can apply the remaining run deadline to its wait. */
    @FunctionalInterface
    public interface DeadlineAwarePermitSupplier {
        /** Acquires a permit within an optional remaining run-budget duration. */
        AutoCloseable acquire(RunKey runKey, CancellationToken cancellation, Duration remainingWait);
    }

    /**
     * Classifies mid-flight cancellation using the same safe-vs-unknown side-effect boundary.
     */
    private CompletedCall handleCancellation(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            Duration duration,
            boolean invoked,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        Instant now = clock.instant();
        if (!invoked || isSafeSideEffect(tool)) {
            ToolResult failedResult = ToolResult.error(ABORTED_MESSAGE).withDuration(duration);
            ToolIntent failedIntent = withState(
                    runningIntent, ToolIntentState.FAILED, failedResult, failedResult, now);
            emitToolExecutionEnd(events, lifecycle, runKey, failedIntent, failedResult);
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
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        String safeReason = safeError(reason);
        ToolIntent unknownIntent = withState(runningIntent, ToolIntentState.OUTCOME_UNKNOWN, null, now);
        emitOutcomeUnknown(events, lifecycle, runKey, unknownIntent, safeReason);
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

    /**
     * Applies post-call middleware and output projection without allowing processing failures to
     * overwrite confirmed business execution facts or {@link ToolIntentState#SUCCEEDED}.
     */
    private CompletedCall finalizeCompletedTool(
            RunKey runKey,
            ToolIntent runningIntent,
            AgentTool tool,
            ToolCallContext callContext,
            ToolResult rawResult,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        Duration duration = rawResult.duration();
        ToolResult timedRawResult = rawResult.withDuration(duration);
        ToolResult afterMiddleware = timedRawResult;
        boolean middlewareFailed = false;
        try {
            for (AgentMiddleware middleware : middlewares) {
                afterMiddleware = Objects.requireNonNull(
                        middleware.afterToolCall(callContext, tool, runningIntent.arguments(), afterMiddleware),
                        "afterToolCall result");
            }
        } catch (IntentFenceLostException | IntentPersistenceException | SessionConflictException fatal) {
            throw fatal;
        } catch (RuntimeException error) {
            middlewareFailed = true;
            // Omit error.getMessage() so sensitive receipt fragments never leak into logs or model output.
            LOGGER.warn(
                    "Tool afterToolCall middleware failed after confirmed {} outcome for tool '{}' "
                            + "(executionKey={}, errorType={})",
                    timedRawResult.isError() ? "FAILED" : "SUCCEEDED",
                    runningIntent.toolName(),
                    runningIntent.executionKey(),
                    error.getClass().getSimpleName());
        }
        ToolResult projectedResult;
        if (middlewareFailed) {
            projectedResult = ToolResultProjections.safeDiagnosticResult(
                    runningIntent.executionKey(),
                    timedRawResult.isError(),
                    timedRawResult.terminate(),
                    duration);
        } else {
            ToolResultProjections.ProjectedOutcome projected = ToolResultProjections.projectSafely(
                    outputProjector,
                    callContext,
                    tool,
                    runningIntent.toolName(),
                    runningIntent.executionKey(),
                    afterMiddleware);
            projectedResult = projected.projectedResult().withDuration(duration);
        }
        Instant now = clock.instant();
        // Always derive durable intent state from the raw tool outcome so post-call middleware or
        // projector errors never flip a committed business success into FAILED.
        ToolIntentState terminalState =
                timedRawResult.isError() ? ToolIntentState.FAILED : ToolIntentState.SUCCEEDED;
        ToolIntent completedIntent = withState(
                runningIntent, terminalState, timedRawResult, projectedResult, now);
        emitToolExecutionEnd(events, lifecycle, runKey, completedIntent, projectedResult);
        ToolResultMessage message = new ToolResultMessage(
                completedIntent.toolCallId(),
                completedIntent.toolName(),
                projectedResult.content(),
                projectedResult.isError(),
                now,
                projectedResult.duration());
        return new CompletedCall(completedIntent, tool, projectedResult, message);
    }

    /** Publishes projected live updates only while the execution gate remains open. */
    private void publishUpdate(
            RunKey runKey,
            ToolIntent intent,
            AgentTool tool,
            CancellationToken cancellation,
            ToolResult partial,
            AtomicInteger executionGate,
            BiConsumer<AgentEvent, Long> events) {
        if (partial == null || isExecutionGateClosed(executionGate)) {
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
            if (projected != null && !isExecutionGateClosed(executionGate)) {
                events.accept(new AgentEvent.ToolExecutionUpdate(
                        runKey, intent.toolCallId(), intent.toolName(), projected), null);
            }
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Tool update projection failed for {}: {}",
                    intent.toolName(),
                    safeMessage(error));
        }
    }

    /** Returns whether timeout or completion has closed the tool invocation gate. */
    private static boolean isExecutionGateClosed(AtomicInteger executionGate) {
        int state = executionGate.get();
        return state == GATE_CLOSED_BEFORE_INVOKE || state == GATE_COMPLETED_AFTER_INVOKE;
    }

    /** Awaits one parallel future while propagating fence/store conflicts cleanly. */
    /** Preserves budget failures while awaiting a parallel call so the batch cannot complete. */
    private CompletedCall awaitFuture(
            RunKey runKey,
            Plan plan,
            Future<CompletedCall> future,
            CancellationToken cancellation,
            AtomicBoolean batchAbortedByFence,
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle) {
        try {
            return future.get();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            if (batchAbortedByFence.get()) {
                return lateDroppedPlaceholder(plan.intent(), plan.tool(), clock.instant());
            }
            return closeWithoutExecution(runKey, plan, ABORTED_MESSAGE, events, lifecycle);
        } catch (ExecutionException | CancellationException error) {
            Throwable cause = unwrap(error);
            if (cause instanceof IntentFenceLostException fenceLost) {
                throw fenceLost;
            }
            if (cause instanceof IntentPersistenceException persistenceFailure) {
                throw persistenceFailure;
            }
            if (cause instanceof SessionConflictException conflict) {
                throw conflict;
            }
            if (cause instanceof JaException ja && ja.errorCode() == JaErrorCode.BUDGET_EXCEEDED) {
                throw ja;
            }
            if (batchAbortedByFence.get()) {
                return lateDroppedPlaceholder(plan.intent(), plan.tool(), clock.instant());
            }
            if (cancellation.isCancelled()) {
                return closeWithoutExecution(runKey, plan, ABORTED_MESSAGE, events, lifecycle);
            }
            ToolResult failed = ToolResult.error(
                    safeError("Tool execution failed: " + safeMessage(cause)));
            Instant now = clock.instant();
            ToolIntent updated = withState(plan.intent(), ToolIntentState.FAILED, failed, failed, now);
            emitToolExecutionEnd(events, lifecycle, runKey, updated, failed);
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

    /**
     * Persists a terminal tool outcome together with its transaction-owned {@code tool.execution_end}
     * milestone draft before emitting the live event with the exact committed journal cursor.
     */
    private static void emitToolExecutionEnd(
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle,
            RunKey runKey,
            ToolIntent updatedIntent,
            ToolResult projectedResult) {
        JournalEventDraft draft = new JournalEventDraft(
                "tool.execution_end",
                null,
                AgentEventWireCodec.encodeToolExecutionEndPayload(
                        updatedIntent.toolCallId(),
                        updatedIntent.toolName(),
                        updatedIntent.executionKey(),
                        projectedResult));
        CommitResult committed = lifecycle.onOutcome(updatedIntent, List.of(draft));
        events.accept(
                new AgentEvent.ToolExecutionEnd(
                        runKey,
                        updatedIntent.toolCallId(),
                        updatedIntent.toolName(),
                        updatedIntent.executionKey(),
                        projectedResult),
                cursorForEvent(committed, "tool.execution_end"));
    }

    /**
     * Persists an {@code OUTCOME_UNKNOWN} transition together with its canonical milestone draft
     * before emitting the live event with the exact committed journal cursor.
     */
    private static void emitOutcomeUnknown(
            BiConsumer<AgentEvent, Long> events,
            IntentLifecycleListener lifecycle,
            RunKey runKey,
            ToolIntent unknownIntent,
            String reason) {
        JournalEventDraft draft = RunTransitionRules.toolOutcomeUnknownDraft(
                unknownIntent.batchId(),
                unknownIntent.callIndex(),
                unknownIntent.toolCallId(),
                unknownIntent.toolName(),
                unknownIntent.executionKey(),
                reason);
        CommitResult committed = lifecycle.onOutcome(unknownIntent, List.of(draft));
        events.accept(
                new AgentEvent.ToolOutcomeUnknown(
                        runKey,
                        unknownIntent.batchId(),
                        unknownIntent.callIndex(),
                        unknownIntent.toolCallId(),
                        unknownIntent.toolName(),
                        unknownIntent.executionKey(),
                        reason),
                cursorForEvent(committed, "tool.outcome_unknown"));
    }

    /** Extracts the committed journal cursor matching {@code eventType}, or {@code null} if absent. */
    private static Long cursorForEvent(CommitResult committed, String eventType) {
        if (committed == null || committed.appendedEvents().isEmpty()) {
            return null;
        }
        for (JournalEvent event : committed.appendedEvents()) {
            if (eventType.equals(event.eventType())) {
                return event.cursor();
            }
        }
        return null;
    }

    /** Copies an intent into a validated target state while preserving identity and execution key. */
    private static ToolIntent withState(
            ToolIntent intent, ToolIntentState targetState, ToolResult result, Instant updatedAt) {
        return withState(intent, targetState, result, null, updatedAt);
    }

    /**
     * Copies an intent into a validated target state while keeping the durable business receipt
     * separate from the bounded safe projected result.
     */
    private static ToolIntent withState(
            ToolIntent intent,
            ToolIntentState targetState,
            ToolResult result,
            ToolResult projectedResult,
            Instant updatedAt) {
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
                updatedAt,
                intent.origin(),
                projectedResult);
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

        /**
         * Called once when an intent reaches a terminal result or {@code OUTCOME_UNKNOWN}, allowing
         * durable stores to append transaction-owned milestone drafts atomically and return the
         * committed {@link CommitResult} carrying exact journal cursors.
         *
         * @param updatedIntent finalized intent snapshot with durable receipt and optional projection
         * @param events canonical milestone drafts committed atomically with the intent outcome
         * @return commit outcome with appended journal events, or {@code null} when unjournaled
         */
        default CommitResult onOutcome(ToolIntent updatedIntent, List<JournalEventDraft> events) {
            onOutcome(updatedIntent);
            return null;
        }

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

    /**
     * Signals that persisting a durable intent transition ({@code onRunning} or {@code onOutcome})
     * failed with a non-fence storage error.
     *
     * <p>{@code ToolBatchExecutor} propagates this directly out of {@code execute(...)} without
     * turning it into a tool error or retrying {@code onOutcome}, allowing {@code RunEngine} to
     * park the run in {@code OUTCOME_UNKNOWN} (or exit with the durable {@code RUNNING} intent
     * intact) instead of falsely closing the run as {@code FAILED}.
     */
    public static final class IntentPersistenceException extends RuntimeException {
        /** Creates an intent-persistence failure signal with diagnostic context. */
        public IntentPersistenceException(String message) {
            super(message);
        }

        /** Creates an intent-persistence failure signal preserving the underlying storage error. */
        public IntentPersistenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Formats the cancellation reason for a parallel-batch abort exception. */
    private static String abortReason(RuntimeException error) {
        return (error instanceof IntentFenceLostException || error instanceof SessionConflictException)
                ? "Execution fence lost in parallel tool batch"
                : "Intent persistence failure in parallel tool batch";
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

    /** Synchronized idempotent holder guaranteeing admission permits never leak across races. */
    private static final class PermitHolder {
        private AutoCloseable permit;
        private boolean closed;

        private synchronized boolean attach(AutoCloseable acquired) {
            if (closed) {
                return false;
            }
            this.permit = acquired;
            return true;
        }

        private void release() {
            AutoCloseable toClose;
            synchronized (this) {
                if (closed) {
                    return;
                }
                closed = true;
                toClose = permit;
                permit = null;
            }
            closeQuietly(toClose, "tool admission permit");
        }
    }
}
