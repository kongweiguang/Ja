/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;

import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.LiveRunEvent;
import io.github.kongweiguang.ja.agent.internal.QueueDrainMode;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified generic run handle backing live, suspended, and store-restored runs in Ja 1.0.
 *
 * <p>Replaces the legacy split between plain, structured, and restored run handles. Every emitted
 * event is delivered through both the replayable {@link DefaultEventStream} and the pluggable
 * {@link LiveEventChannel} in matching order, with live-channel failures strictly isolated so
 * transient delivery issues never abort execution.
 *
 * @author kongweiguang
 * @param <T> decoded terminal output type
 */
final class DefaultAgentRun<T> implements AgentRun<T>, RunEngine.RunHandle {
    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultAgentRun.class);
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final RunKey runKey;
    private final DefaultEventStream<AgentEvent, AgentResult<T>> events;
    private final LiveEventChannel liveEventChannel;
    private final long streamEpoch;
    private final Clock clock;
    private final CancellationTokenSource cancellation;
    private final OutputContract<T> outputContract;
    private final Supplier<ToolCatalog> toolCatalogSupplier;
    private final String systemPrompt;
    private final Supplier<List<PromptSection>> promptSectionsSupplier;
    private final Supplier<RunEngine.TurnCatalogSnapshot> turnCatalogSnapshotSupplier;
    private final ContextManager contextManager;
    private final Integer maxTokens;
    private final Double temperature;
    private final Function<QueueDrainMode, List<UserMessage>> steeringDrainer;
    private final Function<QueueDrainMode, List<UserMessage>> followUpDrainer;
    private final BiConsumer<DefaultAgentRun<?>, String> abortCallback;
    private final Consumer<DefaultAgentRun<?>> parkCallback;
    private final Consumer<DefaultAgentRun<?>> terminalCallback;
    private final List<AgentMiddleware> middlewares;
    private final boolean restoredSnapshot;

    private final AtomicReference<RunState> state;
    private final AtomicReference<AgentResult<T>> terminalResult = new AtomicReference<>();
    private final AtomicReference<ExecutionFence> fence = new AtomicReference<>();
    private final AtomicBoolean shutdownRequested = new AtomicBoolean();
    private final AtomicBoolean pendingCancelWhileParking = new AtomicBoolean();
    private final AtomicBoolean observationFailed = new AtomicBoolean();
    private final AtomicLong liveSequence = new AtomicLong();
    private final Object publishLock = new Object();
    private final Map<String, Long> pendingCommittedCursors = new HashMap<>();
    private final Object observerLock = new Object();
    private final List<ObservedSubscription> observedSubscriptions = new ArrayList<>();
    private boolean observersRegistered;
    private boolean observersClosed;

    /**
     * Creates a run handle for an accepted, suspended, or resumed execution.
     *
     * @param runKey tenant-scoped run identity
     * @param initialState starting lifecycle state
     * @param liveEventChannel optional transient fan-out channel for live streaming
     * @param clock authoritative clock timestamping live channel envelopes
     * @param cancellation cooperative cancellation token source scoped to the active segment
     * @param outputContract optional structured-output contract governing decoded output
     * @param toolCatalogSupplier supplies the current immutable tool catalog snapshot
     * @param systemPrompt stable leading system prompt text; null normalizes to empty string
     * @param promptSectionsSupplier supplies current merged prompt sections including live extensions
     * @param maxTokens optional explicit model output token cap
     * @param temperature optional sampling temperature override
     * @param steeringDrainer drains inner-loop steering messages
     * @param followUpDrainer drains outer-loop follow-up messages
     * @param abortCallback invoked when aborting an {@code ACCEPTED} or {@code SUSPENDED} run
     *     without an actively running segment
     * @param terminalCallback invoked once before the result future completes
     * @param middlewares middleware chain providing optional lifecycle observers
     */
    DefaultAgentRun(
            RunKey runKey,
            RunState initialState,
            LiveEventChannel liveEventChannel,
            Clock clock,
            CancellationTokenSource cancellation,
            OutputContract<T> outputContract,
            Supplier<ToolCatalog> toolCatalogSupplier,
            String systemPrompt,
            Supplier<List<PromptSection>> promptSectionsSupplier,
            Supplier<RunEngine.TurnCatalogSnapshot> turnCatalogSnapshotSupplier,
            ContextManager contextManager,
            Integer maxTokens,
            Double temperature,
            Function<QueueDrainMode, List<UserMessage>> steeringDrainer,
            Function<QueueDrainMode, List<UserMessage>> followUpDrainer,
            BiConsumer<DefaultAgentRun<?>, String> abortCallback,
            Consumer<DefaultAgentRun<?>> parkCallback,
            Consumer<DefaultAgentRun<?>> terminalCallback,
            List<AgentMiddleware> middlewares) {
        this(
                runKey,
                initialState,
                liveEventChannel,
                1L,
                clock,
                cancellation,
                outputContract,
                toolCatalogSupplier,
                systemPrompt,
                promptSectionsSupplier,
                turnCatalogSnapshotSupplier,
                contextManager,
                maxTokens,
                temperature,
                steeringDrainer,
                followUpDrainer,
                abortCallback,
                parkCallback,
                terminalCallback,
                middlewares,
                false);
    }

    /** Creates a live run handle bound to an explicit {@code streamEpoch}. */
    DefaultAgentRun(
            RunKey runKey,
            RunState initialState,
            LiveEventChannel liveEventChannel,
            long streamEpoch,
            Clock clock,
            CancellationTokenSource cancellation,
            OutputContract<T> outputContract,
            Supplier<ToolCatalog> toolCatalogSupplier,
            String systemPrompt,
            Supplier<List<PromptSection>> promptSectionsSupplier,
            Supplier<RunEngine.TurnCatalogSnapshot> turnCatalogSnapshotSupplier,
            ContextManager contextManager,
            Integer maxTokens,
            Double temperature,
            Function<QueueDrainMode, List<UserMessage>> steeringDrainer,
            Function<QueueDrainMode, List<UserMessage>> followUpDrainer,
            BiConsumer<DefaultAgentRun<?>, String> abortCallback,
            Consumer<DefaultAgentRun<?>> parkCallback,
            Consumer<DefaultAgentRun<?>> terminalCallback,
            List<AgentMiddleware> middlewares) {
        this(
                runKey,
                initialState,
                liveEventChannel,
                streamEpoch,
                clock,
                cancellation,
                outputContract,
                toolCatalogSupplier,
                systemPrompt,
                promptSectionsSupplier,
                turnCatalogSnapshotSupplier,
                contextManager,
                maxTokens,
                temperature,
                steeringDrainer,
                followUpDrainer,
                abortCallback,
                parkCallback,
                terminalCallback,
                middlewares,
                false);
    }

    /** Creates a live or store-restored run handle with explicit restored-snapshot ownership. */
    private DefaultAgentRun(
            RunKey runKey,
            RunState initialState,
            LiveEventChannel liveEventChannel,
            long streamEpoch,
            Clock clock,
            CancellationTokenSource cancellation,
            OutputContract<T> outputContract,
            Supplier<ToolCatalog> toolCatalogSupplier,
            String systemPrompt,
            Supplier<List<PromptSection>> promptSectionsSupplier,
            Supplier<RunEngine.TurnCatalogSnapshot> turnCatalogSnapshotSupplier,
            ContextManager contextManager,
            Integer maxTokens,
            Double temperature,
            Function<QueueDrainMode, List<UserMessage>> steeringDrainer,
            Function<QueueDrainMode, List<UserMessage>> followUpDrainer,
            BiConsumer<DefaultAgentRun<?>, String> abortCallback,
            Consumer<DefaultAgentRun<?>> parkCallback,
            Consumer<DefaultAgentRun<?>> terminalCallback,
            List<AgentMiddleware> middlewares,
            boolean restoredSnapshot) {
        this.runKey = Objects.requireNonNull(runKey, "runKey");
        this.state = new AtomicReference<>(Objects.requireNonNull(initialState, "initialState"));
        this.liveEventChannel = liveEventChannel;
        this.streamEpoch = streamEpoch;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.cancellation = cancellation == null ? new CancellationTokenSource() : cancellation;
        this.outputContract = outputContract;
        this.toolCatalogSupplier = Objects.requireNonNull(toolCatalogSupplier, "toolCatalogSupplier");
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.promptSectionsSupplier = Objects.requireNonNull(promptSectionsSupplier, "promptSectionsSupplier");
        this.turnCatalogSnapshotSupplier = turnCatalogSnapshotSupplier;
        this.contextManager = contextManager;
        this.maxTokens = maxTokens;
        this.temperature = temperature;
        this.steeringDrainer = Objects.requireNonNull(steeringDrainer, "steeringDrainer");
        this.followUpDrainer = Objects.requireNonNull(followUpDrainer, "followUpDrainer");
        this.abortCallback = abortCallback;
        this.parkCallback = parkCallback;
        this.terminalCallback = terminalCallback;
        this.middlewares = middlewares == null ? List.of() : List.copyOf(middlewares);
        this.restoredSnapshot = restoredSnapshot;
        this.events = new DefaultEventStream<>(
                DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                () -> abort("Event stream cancelled"));
    }

    /**
     * Reconstructs an already-completed handle directly from a durable {@link StoredRun} record,
     * eliminating the separate {@code RestoredAgentRun} type.
     *
     * @param stored durable terminal run record
     * @param contract resolved structured-output contract when present
     * @param decodedValue decoded structured or text terminal value, if available
     * @param liveEventChannel optional live channel reference
     * @param clock authoritative clock
     * @param <T> decoded terminal output type
     * @return terminal run handle whose result future is already resolved
     */
    static <T> DefaultAgentRun<T> restoredTerminal(
            StoredRun stored,
            OutputContract<T> contract,
            T decodedValue,
            LiveEventChannel liveEventChannel,
            Clock clock) {
        Objects.requireNonNull(stored, "stored");
        if (!stored.state().isTerminal()) {
            throw JaException.invalidArgument(
                    "restoredTerminal requires a terminal StoredRun state: " + stored.state());
        }
        JaException failure = buildStoredFailure(stored);
        Usage usage = stored.accounting().consumedUsage();
        AgentResult<T> result = new AgentResult<>(
                stored.key(),
                stored.state(),
                null,
                decodedValue,
                usage,
                stored.accounting(),
                stored.accounting().turnCount(),
                stored.accounting().activeDuration(),
                failure,
                stored.errorMessage());
        return restoredTerminal(stored, contract, result, liveEventChannel, 1L, clock);
    }

    /**
     * Reconstructs an already-completed handle using a fully resolved {@link AgentResult}
     * (including restored {@code finalMessage} and decoded structured DTO).
     */
    static <T> DefaultAgentRun<T> restoredTerminal(
            StoredRun stored,
            OutputContract<T> contract,
            AgentResult<T> resolvedResult,
            LiveEventChannel liveEventChannel,
            long streamEpoch,
            Clock clock) {
        Objects.requireNonNull(stored, "stored");
        Objects.requireNonNull(resolvedResult, "resolvedResult");
        if (!stored.state().isTerminal()) {
            throw JaException.invalidArgument(
                    "restoredTerminal requires a terminal StoredRun state: " + stored.state());
        }
        DefaultAgentRun<T> handle = new DefaultAgentRun<>(
                stored.key(),
                stored.state(),
                liveEventChannel,
                streamEpoch,
                clock,
                new CancellationTokenSource(),
                contract,
                ToolCatalog::new,
                "",
                List::of,
                null,
                null,
                null,
                null,
                ignored -> List.of(),
                ignored -> List.of(),
                null,
                null,
                null,
                List.of());
        handle.terminalResult.set(resolvedResult);
        AgentEvent terminalEvent = terminalEventFor(stored.key(), resolvedResult);
        handle.events.complete(terminalEvent, resolvedResult);
        return handle;
    }

    /**
     * Reconstructs a non-terminal handle backed by durable state so callers can inspect status and
     * route cancellation through the owning session after a process restart.
     *
     * @param stored durable non-terminal run record
     * @param contract resolved structured-output contract when present
     * @param liveEventChannel optional live channel reference
     * @param clock authoritative clock
     * @param abortCallback callback routing abort requests to the session coordinator
     * @param <T> decoded terminal output type
     * @return addressable non-terminal run handle
     */
    static <T> DefaultAgentRun<T> restoredSnapshot(
            StoredRun stored,
            OutputContract<T> contract,
            LiveEventChannel liveEventChannel,
            Clock clock,
            BiConsumer<DefaultAgentRun<?>, String> abortCallback) {
        return restoredSnapshot(stored, contract, liveEventChannel, 1L, clock, abortCallback);
    }

    /** Reconstructs a non-terminal handle bound to an explicit {@code streamEpoch}. */
    static <T> DefaultAgentRun<T> restoredSnapshot(
            StoredRun stored,
            OutputContract<T> contract,
            LiveEventChannel liveEventChannel,
            long streamEpoch,
            Clock clock,
            BiConsumer<DefaultAgentRun<?>, String> abortCallback) {
        Objects.requireNonNull(stored, "stored");
        DefaultAgentRun<T> handle = new DefaultAgentRun<>(
                stored.key(),
                stored.state(),
                liveEventChannel,
                streamEpoch,
                clock,
                new CancellationTokenSource(),
                contract,
                ToolCatalog::new,
                "",
                List::of,
                null,
                null,
                null,
                null,
                ignored -> List.of(),
                ignored -> List.of(),
                abortCallback,
                null,
                null,
                List.of(),
                true);
        if (stored.fence() != null) {
            handle.fence.set(stored.fence());
        }
        return handle;
    }

    /**
     * Registers fault-isolated middleware observers once before the run emits its first event.
     *
     * <p>Because observers attach to {@link #events}, terminal delivery and shutdown happen in
     * strict FIFO order behind all preceding streaming events.
     */
    void registerObservers() {
        synchronized (observerLock) {
            if (observersRegistered || observersClosed) {
                return;
            }
            observersRegistered = true;
        }
        for (AgentMiddleware middleware : middlewares) {
            Optional<EventSubscriber<AgentEvent>> observer;
            try {
                observer = middleware.observeRun(runKey);
            } catch (Throwable error) {
                logFailure("observer registration", error);
                continue;
            }
            if (observer == null || observer.isEmpty()) {
                continue;
            }
            ObservedSubscription subscription = new ObservedSubscription(observer.get());
            try {
                subscription.attach(events.subscribe(subscription));
            } catch (Throwable error) {
                logFailure("observer subscription", error);
                continue;
            }
            if (!subscription.isAttached()) {
                continue;
            }
            boolean closeNow;
            synchronized (observerLock) {
                closeNow = observersClosed;
                if (!closeNow) {
                    observedSubscriptions.add(subscription);
                }
            }
            if (closeNow) {
                subscription.close();
            }
        }
    }

    /**
     * Detaches local observers during runtime shutdown without cancelling durable suspended state,
     * allowing another runtime instance to resume the run cleanly.
     */
    void detachForShutdown() {
        shutdownRequested.set(true);
        List<ObservedSubscription> subscriptions;
        synchronized (observerLock) {
            if (observersClosed) {
                return;
            }
            observersClosed = true;
            subscriptions = new ArrayList<>(observedSubscriptions);
            observedSubscriptions.clear();
        }
        for (ObservedSubscription subscription : subscriptions) {
            subscription.close();
        }
    }

    /** Marks this handle as stopped due to graceful runtime shutdown rather than user cancellation. */
    void markShutdownRequested() {
        shutdownRequested.set(true);
    }

    /** Returns {@code true} when runtime shutdown requested cooperative detachment of this run. */
    boolean isShutdownRequested() {
        return shutdownRequested.get();
    }

    /**
     * Reports the active stop cause so {@link RunEngine} distinguishes rolling runtime shutdown
     * from user-initiated business cancellation.
     */
    @Override
    public RunEngine.StopCause stopCause() {
        if (shutdownRequested.get()) {
            return RunEngine.StopCause.RUNTIME_SHUTDOWN;
        }
        if (cancellation.isCancelled()) {
            return RunEngine.StopCause.USER_CANCEL;
        }
        return RunEngine.StopCause.NONE;
    }

    /** Updates the execution fence currently held for this run handle. */
    void fence(ExecutionFence nextFence) {
        fence.set(nextFence);
    }

    /** Returns the most recently assigned execution fence, if any. */
    Optional<ExecutionFence> fence() {
        return Optional.ofNullable(fence.get());
    }

    /** Returns the published terminal result when the run has completed, failed, or cancelled. */
    AgentResult<T> terminalResult() {
        return terminalResult.get();
    }

    /** Returns {@code true} when local observation ended exceptionally without a durable terminal state. */
    boolean isObservationFailed() {
        return observationFailed.get();
    }

    /** Replaces the active cancellation token source when a suspended run is re-claimed. */
    CancellationTokenSource cancellationSource() {
        return cancellation;
    }

    /** Consumes whether cancellation raced with parking into {@code SUSPENDED}. */
    boolean consumePendingCancelWhileParking() {
        return pendingCancelWhileParking.getAndSet(false);
    }

    /** Returns the tenant-scoped run identity. */
    @Override
    public RunKey runKey() {
        return runKey;
    }

    /** Returns the current atomic lifecycle state snapshot. */
    @Override
    public RunState state() {
        return state.get();
    }

    /** Returns the replayable run event stream and terminal result stage. */
    @Override
    public EventStream<AgentEvent, AgentResult<T>> events() {
        return events;
    }

    /**
     * Requests cooperative cancellation and notifies the session coordinator when the run has no
     * actively executing segment ({@code ACCEPTED} or {@code SUSPENDED}).
     *
     * <p>Runs in {@code OUTCOME_UNKNOWN} reject {@code abort} because an operator must explicitly
     * resolve the ambiguous side effect through {@code resolveUnknownOutcome(TERMINATE_RUN)}.
     */
    @Override
    public void abort(String reason) {
        String effectiveReason = normalizeReason(reason);
        RunState previous;
        while (true) {
            RunState current = state.get();
            if (current.isTerminal()) {
                return;
            }
            if (current == RunState.OUTCOME_UNKNOWN) {
                throw JaException.runOutcomeUnknown(
                        "Cannot abort a run in OUTCOME_UNKNOWN; resolve it via "
                                + "resolveUnknownOutcome(TERMINATE_RUN)");
            }
            previous = current;
            if (current == RunState.CANCEL_REQUESTED) {
                break;
            }
            if (!current.canTransitionTo(RunState.CANCEL_REQUESTED)) {
                break;
            }
            if (state.compareAndSet(current, RunState.CANCEL_REQUESTED)) {
                break;
            }
        }
        cancellation.cancel(effectiveReason);
        if (abortCallback != null
                && (restoredSnapshot || previous == RunState.SUSPENDED || previous == RunState.ACCEPTED)) {
            abortCallback.accept(this, effectiveReason);
        }
    }

    /** Returns the cooperative cancellation token bound to this run. */
    @Override
    public CancellationToken cancellation() {
        return cancellation;
    }

    /**
     * Atomically transitions lifecycle state while enforcing {@link RunState#canTransitionTo}.
     *
     * <p>The {@code parkCallback} runs only after the CAS succeeds so losing retries never detach
     * permits prematurely. Concurrent {@code abort()} requests moving the run to
     * {@code CANCEL_REQUESTED} are tolerated on {@code RUNNING} and {@code SUSPENDED} transitions
     * so the engine observes cancellation cleanly instead of throwing.
     *
     * @param target desired next state
     */
    @Override
    public void transitionState(RunState target) {
        Objects.requireNonNull(target, "target");
        while (true) {
            RunState current = state.get();
            if (current == target) {
                return;
            }
            if (current == RunState.CANCEL_REQUESTED
                    && (target == RunState.RUNNING || target == RunState.SUSPENDED)) {
                if (target == RunState.SUSPENDED) {
                    // Preserve the race signal so onSegmentExited/dispatchSegment converges the
                    // durably parked batch instead of leaving it silently suspended and cancelled.
                    pendingCancelWhileParking.set(true);
                }
                return;
            }
            RunState next = current.transitionTo(target);
            if (state.compareAndSet(current, next)) {
                if (parkCallback != null
                        && (next == RunState.SUSPENDED || next == RunState.OUTCOME_UNKNOWN)) {
                    try {
                        parkCallback.accept(this);
                    } catch (RuntimeException error) {
                        logFailure("park callback", error);
                    }
                }
                return;
            }
        }
    }

    /**
     * Records committed journal cursors for milestone event types that are emitted immediately
     * after store commit so live delivery envelopes support O(1) cursor deduplication.
     */
    @Override
    public void onCommittedEvents(List<JournalEvent> appendedEvents) {
        if (appendedEvents == null || appendedEvents.isEmpty()) {
            return;
        }
        synchronized (publishLock) {
            for (JournalEvent journalEvent : appendedEvents) {
                String type = journalEvent.eventType();
                if ("run.started".equals(type)
                        || "suspension.opened".equals(type)
                        || "run.suspended".equals(type)
                        || "run.completed".equals(type)
                        || "run.cancelled".equals(type)
                        || "run.failed".equals(type)
                        || "message.end".equals(type)) {
                    pendingCommittedCursors.put(type, journalEvent.cursor());
                }
            }
        }
    }

    /**
     * Publishes a non-terminal event to both the replayable stream and {@link LiveEventChannel}
     * while isolating live-channel faults from execution.
     */
    @Override
    public void emit(AgentEvent event) {
        emitWithJournalCursor(event, null);
    }

    /**
     * Publishes a non-terminal event attaching an explicit committed {@code journalCursor} so live
     * listeners can deduplicate against journal replay without mutating cursor tracking maps.
     */
    @Override
    public void emit(AgentEvent event, Long journalCursor) {
        emitWithJournalCursor(event, journalCursor);
    }

    /**
     * Publishes a non-terminal event attaching an explicit committed {@code journalCursor} when
     * the caller already holds the durable {@code CommitResult}.
     */
    void emitWithJournalCursor(AgentEvent event, Long explicitJournalCursor) {
        Objects.requireNonNull(event, "event");
        synchronized (publishLock) {
            if (!events.emit(event)) {
                return;
            }
            publishToLiveChannel(event, explicitJournalCursor);
        }
    }

    /**
     * Performs idempotent terminal completion, notifying session bookkeeping before completing the
     * event stream so waiters never observe a completed future with a still-busy session slot.
     */
    @Override
    public void complete(AgentResult<?> result) {
        completeInternal(result, true);
    }

    /**
     * Completes a duplicate/sibling observer handle without publishing a second terminal envelope
     * onto {@link LiveEventChannel}.
     */
    void completeSilently(AgentResult<?> result) {
        completeInternal(result, false);
    }

    /**
     * Transitions this handle to terminal state, runs {@code terminalCallback}, completes the
     * replayable stream, and optionally publishes to {@link LiveEventChannel}.
     *
     * @return {@code true} when this invocation won the terminal CAS and transitioned the handle
     */
    boolean completeInternal(AgentResult<?> result, boolean publishLive) {
        Objects.requireNonNull(result, "result");
        if (!runKey.equals(result.runKey())) {
            throw JaException.invalidArgument("AgentResult runKey does not match run handle");
        }
        @SuppressWarnings("unchecked")
        AgentResult<T> typedResult = (AgentResult<T>) result;
        if (observationFailed.get() || !terminalResult.compareAndSet(null, typedResult)) {
            return false;
        }
        forceTerminalState(typedResult.state());
        if (terminalCallback != null) {
            try {
                terminalCallback.accept(this);
            } catch (RuntimeException error) {
                logFailure("terminal callback", error);
            }
        }
        AgentEvent terminalEvent = terminalEventFor(runKey, typedResult);
        synchronized (publishLock) {
            events.complete(terminalEvent, typedResult);
            if (publishLive) {
                publishToLiveChannel(terminalEvent, null);
            }
        }
        return true;
    }

    /**
     * Ends local observation exceptionally when durable state is missing or unresolvable, without
     * fabricating a terminal {@code FAILED} or {@code CANCELLED} {@link AgentResult}.
     */
    void failObservation(Throwable error) {
        Objects.requireNonNull(error, "error");
        if (terminalResult.get() != null || !observationFailed.compareAndSet(false, true)) {
            return;
        }
        if (terminalCallback != null) {
            try {
                terminalCallback.accept(this);
            } catch (RuntimeException callbackError) {
                logFailure("terminal callback", callbackError);
            }
        }
        synchronized (publishLock) {
            events.fail(error);
        }
    }

    /** Drains inner-loop steering messages using the requested drain mode. */
    @Override
    public List<UserMessage> drainSteering(QueueDrainMode mode) {
        Objects.requireNonNull(mode, "mode");
        return steeringDrainer.apply(mode);
    }

    /** Drains outer-loop follow-up messages using the requested drain mode. */
    @Override
    public List<UserMessage> drainFollowUp(QueueDrainMode mode) {
        Objects.requireNonNull(mode, "mode");
        return followUpDrainer.apply(mode);
    }

    /** Returns the optional structured-output contract governing this run. */
    @Override
    public OutputContract<?> outputContract() {
        return outputContract;
    }

    /** Returns the current immutable tool catalog snapshot visible to the run engine. */
    @Override
    public ToolCatalog currentToolCatalog() {
        return toolCatalogSupplier.get();
    }

    /** Returns the effective stable leading system prompt text for this run. */
    @Override
    public String systemPrompt() {
        return systemPrompt;
    }

    /** Returns ordered prompt sections merged dynamically from base, profile, and extensions. */
    @Override
    public List<PromptSection> promptSections() {
        return promptSectionsSupplier.get();
    }

    /** Captures one atomic extension view yielding matching tools, sections, and contributors. */
    @Override
    public RunEngine.TurnCatalogSnapshot captureTurnCatalog() {
        if (turnCatalogSnapshotSupplier != null) {
            return turnCatalogSnapshotSupplier.get();
        }
        return new RunEngine.TurnCatalogSnapshot(currentToolCatalog(), promptSections(), null);
    }

    /** Returns the per-session context manager isolating anchor and calibration state. */
    @Override
    public ContextManager contextManager() {
        return contextManager;
    }

    /** Returns the optional explicit model output token cap for this run. */
    @Override
    public Integer maxTokens() {
        return maxTokens;
    }

    /** Returns the optional sampling temperature override for this run. */
    @Override
    public Double temperature() {
        return temperature;
    }

    /** Transitions to {@code target}, stepping through {@code CANCEL_REQUESTED} when required. */
    private void forceTerminalState(RunState target) {
        while (true) {
            RunState current = state.get();
            if (current.isTerminal()) {
                return;
            }
            if (current.canTransitionTo(target)) {
                if (state.compareAndSet(current, target)) {
                    return;
                }
                continue;
            }
            if (target == RunState.CANCELLED && current.canTransitionTo(RunState.CANCEL_REQUESTED)) {
                if (state.compareAndSet(current, RunState.CANCEL_REQUESTED)) {
                    continue;
                }
                continue;
            }
            LOGGER.warn(
                    "Forcing terminal state {} from {} for run {}",
                    target,
                    current,
                    runKey.runId());
            if (state.compareAndSet(current, target)) {
                return;
            }
        }
    }

    /**
     * Publishes one live event envelope attaching an explicit committed {@code journalCursor}, a
     * cursor recorded by {@link #onCommittedEvents(List)}, or {@code null} for ephemeral events.
     * Caller must hold {@link #publishLock}.
     */
    private void publishToLiveChannel(AgentEvent event, Long explicitJournalCursor) {
        Long journalCursor;
        if (explicitJournalCursor != null) {
            clearPendingCommittedCursor(event);
            journalCursor = explicitJournalCursor;
        } else {
            journalCursor = takePendingCommittedCursor(event);
        }
        if (liveEventChannel == null) {
            return;
        }
        LiveRunEvent envelope = new LiveRunEvent(
                runKey, streamEpoch, liveSequence.incrementAndGet(), journalCursor, event);
        try {
            liveEventChannel.publish(runKey, envelope);
        } catch (Throwable error) {
            logFailure("live event channel publish", error);
        }
    }

    /**
     * Pops the committed journal cursor matching {@code event}, checking {@code eventType:toolCallId}
     * first for parallel tool milestones before falling back to {@code eventType}.
     * Caller must hold {@link #publishLock}.
     */
    private Long takePendingCommittedCursor(AgentEvent event) {
        String eventType = AgentEvent.eventType(event);
        String toolCallId = extractEventToolCallId(event);
        if (toolCallId != null) {
            Long keyed = pendingCommittedCursors.remove(eventType + ":" + toolCallId);
            if (keyed != null) {
                return keyed;
            }
        }
        return pendingCommittedCursors.remove(eventType);
    }

    /**
     * Removes any stale queued cursor matching {@code event} when an explicit transactional cursor
     * supersedes it so subsequent events never inherit an obsolete cursor.
     * Caller must hold {@link #publishLock}.
     */
    private void clearPendingCommittedCursor(AgentEvent event) {
        String eventType = AgentEvent.eventType(event);
        String toolCallId = extractEventToolCallId(event);
        if (toolCallId != null) {
            pendingCommittedCursors.remove(eventType + ":" + toolCallId);
        }
        pendingCommittedCursors.remove(eventType);
    }

    /** Extracts {@code toolCallId} for tool-scoped milestone events, or {@code null} otherwise. */
    private static String extractEventToolCallId(AgentEvent event) {
        return switch (event) {
            case AgentEvent.ToolExecutionEnd end -> end.toolCallId();
            case AgentEvent.ToolOutcomeUnknown unknown -> unknown.toolCallId();
            default -> null;
        };
    }

    /** Constructs the canonical terminal lifecycle event matching {@code result.state()}. */
    private static AgentEvent terminalEventFor(RunKey runKey, AgentResult<?> result) {
        if (result.state() == RunState.COMPLETED) {
            return new AgentEvent.RunCompleted(runKey, result);
        }
        JaException failure = result.failure();
        if (failure == null) {
            String message = result.terminationReason() == null || result.terminationReason().isBlank()
                    ? (result.state() == RunState.CANCELLED ? "Run cancelled" : "Run failed")
                    : result.terminationReason();
            failure = result.state() == RunState.CANCELLED
                    ? JaException.cancelled(message)
                    : JaException.internalError(message, null);
        }
        return new AgentEvent.RunFailed(runKey, failure, result.state());
    }

    /** Reconstructs a typed failure for restored non-completed durable runs. */
    private static JaException buildStoredFailure(StoredRun stored) {
        if (stored.state() == RunState.COMPLETED) {
            return null;
        }
        String message = stored.errorMessage() == null || stored.errorMessage().isBlank()
                ? (stored.state() == RunState.CANCELLED ? "Run cancelled" : "Run failed")
                : stored.errorMessage();
        return stored.state() == RunState.CANCELLED
                ? JaException.cancelled(message)
                : JaException.internalError(message, null);
    }

    /** Normalizes blank cancellation reasons to a safe non-blank diagnostic string. */
    private static String normalizeReason(String reason) {
        return reason == null || reason.isBlank() ? "Cancelled" : reason;
    }

    /** Logs a sanitized warning without exposing raw arguments or credentials. */
    private void logFailure(String phase, Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        LOGGER.warn(
                "Failed {} for run {}: {}",
                phase,
                runKey.runId(),
                SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS));
    }

    /**
     * Serializes one middleware observer so terminal delivery and completion fire at most once and
     * close handles always release resources safely.
     */
    private static final class ObservedSubscription implements EventSubscriber<AgentEvent> {
        private final EventSubscriber<AgentEvent> delegate;
        private final AtomicBoolean terminalDelivered = new AtomicBoolean();
        private final AtomicBoolean completed = new AtomicBoolean();
        private AutoCloseable handle;
        private boolean closed;

        private ObservedSubscription(EventSubscriber<AgentEvent> delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        private void attach(AutoCloseable handle) {
            if (handle != null) {
                this.handle = handle;
            }
        }

        private boolean isAttached() {
            return handle != null;
        }

        @Override
        public synchronized void onEvent(SequencedEvent<AgentEvent> event) {
            if (closed) {
                return;
            }
            if (isTerminal(event.event()) && !terminalDelivered.compareAndSet(false, true)) {
                return;
            }
            delegate.onEvent(event);
        }

        @Override
        public synchronized void onError(Throwable error) {
            if (closed || !completed.compareAndSet(false, true)) {
                return;
            }
            try {
                delegate.onError(error);
            } catch (Throwable callbackError) {
                LOGGER.warn("Failed middleware observer error callback", callbackError);
            } finally {
                close();
            }
        }

        @Override
        public synchronized void onComplete() {
            if (closed || !completed.compareAndSet(false, true)) {
                return;
            }
            try {
                delegate.onComplete();
            } catch (Throwable callbackError) {
                LOGGER.warn("Failed middleware observer completion callback", callbackError);
            } finally {
                close();
            }
        }

        private synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (delegate instanceof AutoCloseable closeable) {
                try {
                    closeable.close();
                } catch (Exception error) {
                    LOGGER.warn("Failed to close middleware observer resource", error);
                }
            }
            if (handle != null) {
                try {
                    handle.close();
                } catch (Exception error) {
                    LOGGER.warn("Failed to close middleware observer subscription", error);
                }
            }
        }

        private static boolean isTerminal(AgentEvent event) {
            return event instanceof AgentEvent.RunCompleted || event instanceof AgentEvent.RunFailed;
        }
    }
}
