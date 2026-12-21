/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Mutable run handle whose state transitions, exclusive execution segments, lifecycle observers,
 * and terminal publication are atomic and idempotent.
 *
 * <p>Only one execution segment may own the loop at a time. A suspended segment exits while the
 * handle stays addressable; a later {@link #scheduleResume(ApprovalClaim)} queues one resume claim
 * and atomically acquires the segment guard before scheduling the resumed virtual-thread segment.
 *
 * @author kongweiguang
 */
final class DefaultAgentRun implements AgentRun {
    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultAgentRun.class);

    private final AgentSession session;
    private final String runId;
    private final List<Message> initialMessages;
    private final AgentLoop loop;
    private final ExecutorService executor;
    private final CancellationTokenSource cancellation;
    private final OutputContract<?> outputContract;
    private final String firstEntryId;
    private final String operationKey;
    private final int depth;
    private final String parentSessionId;
    private final String parentRunId;
    private final Consumer<DefaultAgentRun> terminalCallback;
    private final Instant createdAt;
    private final AtomicReference<RunState> state = new AtomicReference<>(RunState.ACCEPTED);
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean segmentActive = new AtomicBoolean();
    private final AtomicReference<ApprovalClaim> pendingResume = new AtomicReference<>();
    private final DefaultEventStream<AgentEvent, AgentResult> events;
    private final Object completionLock = new Object();
    private final Object observerLock = new Object();
    private final List<ObservedSubscription> observedSubscriptions = new ArrayList<>();
    private final Object structuredLock = new Object();
    private final List<CompletableFuture<StructuredResult<?>>> structuredFutures = new ArrayList<>();

    private volatile AgentResult terminalResult;
    private volatile StructuredResult<?> structuredOutcome;
    private volatile String currentAssistantEntryId;
    private boolean observersRegistered;
    private boolean observersClosed;

    /** Creates an accepted run with full Phase 8 metadata; the session publishes it before starting. */
    DefaultAgentRun(
            AgentSession session,
            String runId,
            List<Message> initialMessages,
            AgentLoop loop,
            ExecutorService executor,
            CancellationTokenSource cancellation,
            OutputContract<?> outputContract,
            String firstEntryId,
            String operationKey,
            int depth,
            String parentSessionId,
            String parentRunId,
            Consumer<DefaultAgentRun> terminalCallback) {
        this.session = Objects.requireNonNull(session, "session");
        this.runId = Objects.requireNonNull(runId, "runId");
        this.initialMessages = List.copyOf(Objects.requireNonNull(initialMessages, "initialMessages"));
        this.loop = Objects.requireNonNull(loop, "loop");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.cancellation = cancellation == null ? new CancellationTokenSource() : cancellation;
        this.outputContract = outputContract;
        this.firstEntryId = firstEntryId;
        this.operationKey = operationKey;
        this.depth = depth;
        this.parentSessionId = parentSessionId;
        this.parentRunId = parentRunId;
        this.terminalCallback = Objects.requireNonNull(terminalCallback, "terminalCallback");
        this.createdAt = session.runtime().clock().instant();
        events = new DefaultEventStream<>(
                DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY,
                DefaultEventStream.DEFAULT_HISTORY_CAPACITY,
                () -> abort("Event stream cancelled"));
    }

    /** Legacy constructor preserving direct loop tests which need no Phase 8 metadata. */
    DefaultAgentRun(
            AgentSession session,
            String runId,
            List<Message> initialMessages,
            AgentLoop loop,
            ExecutorService executor,
            Consumer<DefaultAgentRun> terminalCallback) {
        this(
                session,
                runId,
                initialMessages,
                loop,
                executor,
                new CancellationTokenSource(),
                null,
                null,
                null,
                0,
                null,
                null,
                terminalCallback);
    }

    /**
     * Initializes a restored suspended handle in {@code WAITING_APPROVAL} before publication; it
     * is never started as a fresh run and only becomes active through {@link #scheduleResume}.
     */
    void initializeWaitingApproval() {
        if (!started.get() && state.compareAndSet(RunState.ACCEPTED, RunState.WAITING_APPROVAL)) {
            return;
        }
        throw JaException.internalError(
                "Cannot initialize waiting approval for run " + runId + " in state " + state.get(),
                null);
    }

    /** Starts the virtual-thread execution once; repeated calls have no additional effect. */
    void start() {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        registerObservers();
        if (!segmentActive.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(() -> {
                try {
                    loop.execute(this, initialMessages);
                } finally {
                    onSegmentFinished();
                }
            });
        } catch (RuntimeException error) {
            segmentActive.set(false);
            loop.failBeforeStart(this, error);
        }
    }

    /**
     * Schedules one exclusive resume segment for a claimed approval batch; only one segment may be
     * active at any time, so a claim arriving during segment teardown is queued until release.
     */
    void scheduleResume(ApprovalClaim claim) {
        Objects.requireNonNull(claim, "claim");
        if (state.get() != RunState.WAITING_APPROVAL) {
            return;
        }
        if (!started.get()) {
            registerObservers();
        }
        if (!pendingResume.compareAndSet(null, claim)) {
            return;
        }
        drainPendingResume();
    }

    /** Acquires the segment guard and schedules a queued resume only while still waiting. */
    private void drainPendingResume() {
        while (true) {
            ApprovalClaim claim = pendingResume.get();
            if (claim == null) {
                return;
            }
            if (!segmentActive.compareAndSet(false, true)) {
                return;
            }
            if (!pendingResume.compareAndSet(claim, null)) {
                segmentActive.set(false);
                continue;
            }
            if (state.get() != RunState.WAITING_APPROVAL) {
                segmentActive.set(false);
                return;
            }
            try {
                executor.execute(() -> {
                    try {
                        loop.resume(this, claim);
                    } finally {
                        onSegmentFinished();
                    }
                });
            } catch (RuntimeException error) {
                segmentActive.set(false);
                loop.failBeforeStart(this, error);
            }
            return;
        }
    }

    /** Releases the active segment guard and launches any resume claim queued during teardown. */
    private void onSegmentFinished() {
        segmentActive.set(false);
        drainPendingResume();
    }

    /** Registers fault-isolated middleware observers before the first lifecycle event is emitted. */
    private void registerObservers() {
        synchronized (observerLock) {
            if (observersRegistered || observersClosed) {
                return;
            }
            observersRegistered = true;
        }
        for (AgentMiddleware middleware : session.runtime().middlewares()) {
            Optional<EventSubscriber<AgentEvent>> observer;
            try {
                observer = middleware.observeRun(session.key(), runId);
            } catch (Throwable error) {
                logObserverFailure("registration", error);
                continue;
            }
            if (observer == null || observer.isEmpty()) {
                continue;
            }
            ObservedSubscription subscription = new ObservedSubscription(observer.get());
            try {
                subscription.attach(events.subscribe(subscription));
            } catch (Throwable error) {
                logObserverFailure("subscription", error);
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
     * Delivers the terminal lifecycle event to registered observers before releasing their handles,
     * so metrics and tracing middleware always observe completion even though stream dispatch is
     * asynchronous. Subscriber failures remain isolated from terminal publication.
     */
    private void completeObservers(AgentEvent terminalEvent) {
        List<ObservedSubscription> subscriptions;
        synchronized (observerLock) {
            if (observersClosed) {
                return;
            }
            observersClosed = true;
            subscriptions = new ArrayList<>(observedSubscriptions);
            observedSubscriptions.clear();
        }
        SequencedEvent<AgentEvent> terminalSequenced = null;
        for (SequencedEvent<AgentEvent> event : events.historySince(0)) {
            if (event.event() == terminalEvent) {
                terminalSequenced = event;
                break;
            }
        }
        for (ObservedSubscription subscription : subscriptions) {
            if (terminalSequenced != null) {
                subscription.deliverTerminal(terminalSequenced);
            }
            subscription.close();
        }
    }

    /** Unsubscribes every retained middleware observer once, isolating broken close handles. */
    private void closeObservers() {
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

    /**
     * Serializes one middleware observer while guaranteeing at most one terminal event and one
     * completion callback even when terminal publication races asynchronous queue draining.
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
                LOGGER.warn(
                        "Failed middleware run observer error callback: {}",
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(callbackError), 256));
            }
        }

        @Override
        public synchronized void onComplete() {
            if (closed) {
                return;
            }
            notifyComplete();
        }

        private synchronized void deliverTerminal(SequencedEvent<AgentEvent> terminalEvent) {
            if (closed) {
                return;
            }
            if (terminalDelivered.compareAndSet(false, true)) {
                try {
                    delegate.onEvent(terminalEvent);
                } catch (Throwable error) {
                    notifyComplete();
                    return;
                }
            }
            notifyComplete();
        }

        private void notifyComplete() {
            if (!completed.compareAndSet(false, true)) {
                return;
            }
            try {
                delegate.onComplete();
            } catch (Throwable callbackError) {
                LOGGER.warn(
                        "Failed middleware run observer completion callback: {}",
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(callbackError), 256));
            }
        }

        private synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (handle != null) {
                closeObserverQuietly(handle);
            }
        }

        private static boolean isTerminal(AgentEvent event) {
            return event instanceof AgentEvent.RunCompleted || event instanceof AgentEvent.RunFailed;
        }
    }

    /** Closes one observer handle without allowing a broken subscriber to affect the run. */
    private static void closeObserverQuietly(AutoCloseable handle) {
        try {
            handle.close();
        } catch (Exception error) {
            LOGGER.warn(
                    "Failed to close middleware run observer: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Logs an observer callback failure with bounded safe diagnostics. */
    private void logObserverFailure(String phase, Throwable error) {
        LOGGER.warn(
                "Failed run observer {} for run {}: {}",
                phase,
                runId,
                SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
    }

    /** Returns the run identity. */
    @Override
    public String runId() {
        return runId;
    }

    /** Returns the owning session identity. */
    @Override
    public String sessionId() {
        return session.sessionId();
    }

    /** Returns the current lifecycle snapshot. */
    @Override
    public RunState state() {
        return state.get();
    }

    /** Returns the replayable run event stream. */
    @Override
    public DefaultEventStream<AgentEvent, AgentResult> events() {
        return events;
    }

    /** Requests cancellation once and leaves terminal closure to the execution loop. */
    @Override
    public void abort(String reason) {
        String effectiveReason = reason == null || reason.isBlank() ? "Cancelled" : reason;
        while (true) {
            RunState current = state.get();
            if (current.isTerminal()) {
                return;
            }
            if (current == RunState.CANCEL_REQUESTED) {
                cancellation.cancel(effectiveReason);
                return;
            }
            RunState next = current.transitionTo(RunState.CANCEL_REQUESTED);
            if (state.compareAndSet(current, next)) {
                cancellation.cancel(effectiveReason);
                return;
            }
        }
    }

    /** Publishes a non-terminal event if the stream is still active. */
    void emit(AgentEvent event) {
        events.emit(event);
    }

    /** Performs one compare-and-set lifecycle transition. */
    void transition(RunState target) {
        while (true) {
            RunState current = state.get();
            RunState next = current.transitionTo(target);
            if (current == next || state.compareAndSet(current, next)) {
                return;
            }
        }
    }

    /** Transitions a running segment to suspended and releases the session execution slot. */
    void markSuspended() {
        transition(RunState.WAITING_APPROVAL);
        session.onRunSuspended(this);
    }

    /**
     * Unsubscribes local middleware observers without cancelling the durable approval checkpoint;
     * used when runtime/session shutdown detaches a waiting handle for cross-process recovery.
     */
    void detachForShutdown() {
        pendingResume.set(null);
        closeObservers();
    }

    /**
     * Completes a waiting handle as cancelled after its durable batch cancellation committed, then
     * publishes the terminal result and event cleanly without waiting for an execution loop.
     */
    void completeCancelledFromWaiting(AgentResult result, AgentEvent.RunFailed terminalEvent) {
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(terminalEvent, "terminalEvent");
        RunState current = state.get();
        if (!current.isTerminal()) {
            if (current != RunState.CANCEL_REQUESTED) {
                transition(RunState.CANCEL_REQUESTED);
            }
            transition(RunState.CANCELLED);
        }
        complete(result, terminalEvent);
    }

    /**
     * Releases the session and records terminal bookkeeping before publishing result, so observers never
     * mistake a completed future for a still-owned session or an unrecorded idempotent operation.
     */
    void complete(AgentResult result, AgentEvent terminalEvent) {
        Objects.requireNonNull(result, "result");
        Objects.requireNonNull(terminalEvent, "terminalEvent");
        synchronized (completionLock) {
            if (terminalResult != null) {
                return;
            }
            terminalResult = result;
        }
        try {
            terminalCallback.accept(this);
        } catch (RuntimeException error) {
            String message = error.getMessage() == null
                    ? error.getClass().getSimpleName()
                    : error.getMessage();
            LOGGER.warn(
                    "Terminal callback failed for run {}: {}",
                    runId,
                    SensitiveDataSanitizer.sanitizeDiagnostic(message, 256));
        } finally {
            completeStructuredFutures(result);
            events.complete(terminalEvent, result);
            completeObservers(terminalEvent);
        }
    }

    /** Returns the terminal result being published for internal completion bookkeeping. */
    AgentResult terminalResult() {
        return terminalResult;
    }

    /** Returns the explicit cancellation token passed to providers and tools. */
    CancellationTokenSource cancellation() {
        return cancellation;
    }

    /** Returns the owning session for internal persistence coordination. */
    AgentSession session() {
        return session;
    }

    /** Returns the initial messages persisted by the session start transaction. */
    List<Message> initialMessages() {
        return initialMessages;
    }

    /** Returns the owning loop for executor wiring. */
    AgentLoop loop() {
        return loop;
    }

    /** Returns the structured-output contract governing this run, when present. */
    OutputContract<?> outputContract() {
        return outputContract;
    }

    /** Returns the first session entry created by this run, when known. */
    String firstEntryId() {
        return firstEntryId;
    }

    /** Returns the optional public idempotency operation key. */
    String operationKey() {
        return operationKey;
    }

    /** Returns the sub-run nesting depth. */
    int depth() {
        return depth;
    }

    /** Returns the optional parent session identity for child runs. */
    String parentSessionId() {
        return parentSessionId;
    }

    /** Returns the optional parent run identity for child runs. */
    String parentRunId() {
        return parentRunId;
    }

    /** Returns the run creation timestamp used for durable run records. */
    Instant createdAt() {
        return createdAt;
    }

    /** Returns the assistant entry currently executing a tool batch, if any. */
    String currentAssistantEntryId() {
        return currentAssistantEntryId;
    }

    /** Sets or clears the assistant entry currently executing a tool batch. */
    void setCurrentAssistantEntryId(String entryId) {
        currentAssistantEntryId = entryId;
    }

    /** Returns the accepted structured terminal result when one was produced. */
    StructuredResult<?> structuredOutcome() {
        return structuredOutcome;
    }

    /** Stores the structured terminal outcome before result publication. */
    void setStructuredOutcome(StructuredResult<?> outcome) {
        structuredOutcome = Objects.requireNonNull(outcome, "outcome");
    }

    /**
     * Attaches a structured-result future completed with the terminal structured outcome exactly
     * once; a future attached after terminal publication completes immediately.
     */
    void attachStructuredFuture(CompletableFuture<StructuredResult<?>> future) {
        Objects.requireNonNull(future, "future");
        StructuredResult<?> outcome = null;
        AgentResult result = null;
        boolean completeNow;
        synchronized (structuredLock) {
            completeNow = terminalResult != null;
            if (!completeNow) {
                structuredFutures.add(future);
                return;
            }
            result = terminalResult;
            outcome = structuredOutcome;
        }
        if (completeNow) {
            completeStructuredFuture(future, result, outcome);
        }
    }

    /** Completes every attached structured future with the terminal structured result. */
    private void completeStructuredFutures(AgentResult result) {
        List<CompletableFuture<StructuredResult<?>>> futures;
        StructuredResult<?> outcome;
        synchronized (structuredLock) {
            futures = new ArrayList<>(structuredFutures);
            structuredFutures.clear();
            outcome = structuredOutcome;
        }
        for (CompletableFuture<StructuredResult<?>> future : futures) {
            completeStructuredFuture(future, result, outcome);
        }
    }

    /** Completes one future from the stored outcome or synthesizes a non-completed null-value result. */
    private static void completeStructuredFuture(
            CompletableFuture<StructuredResult<?>> future,
            AgentResult result,
            StructuredResult<?> outcome) {
        if (outcome != null) {
            future.complete(outcome);
            return;
        }
        if (result.state() != io.github.kongweiguang.ja.agent.domain.run.RunState.COMPLETED) {
            future.complete(new StructuredResult<>(result, null, 0, null));
            return;
        }
        future.completeExceptionally(JaException.outputValidationFailed(
                "Structured run completed without a validated output"));
    }

    /** Returns the latest structured outcome as a raw completed future value for wrappers. */
    static StructuredResult<?> unwrapStructured(Object value) {
        Objects.requireNonNull(value, "value");
        if (value instanceof StructuredResult<?> result) {
            return result;
        }
        if (value instanceof CompletionException error && error.getCause() != null) {
            return unwrapStructured(error.getCause());
        }
        if (value instanceof ExecutionException error && error.getCause() != null) {
            return unwrapStructured(error.getCause());
        }
        throw JaException.internalError("Unexpected structured result value", null);
    }

    /** Extracts a concise safe message for warning logs. */
    private static String safeMessage(Throwable error) {
        return error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
    }
}
