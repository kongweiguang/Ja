/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability.micrometer;

import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.ContextUsage;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.context.CompactionDetails;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionKind;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-run lifecycle subscriber translating all 27 Ja 1.0 {@link AgentEvent} types into
 * low-cardinality metrics and explicit-parent Observation spans.
 *
 * <p>The subscriber owns an atomic per-run state machine ({@code INIT -> ACTIVE <-> WAITING ->
 * TERMINAL}). Gauge adjustments happen only on successful compare-and-set transitions, so duplicate,
 * late, or terminal callbacks can never decrement the same run twice or drive a gauge negative.
 * Every callback traps {@link Throwable} so observability faults never disrupt runtime execution.
 *
 * @author kongweiguang
 */
public final class RunEventSubscriber implements EventSubscriber<AgentEvent>, AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(RunEventSubscriber.class);

    /** Per-run gauge lifecycle states. */
    private enum LifecycleState {
        INIT,
        ACTIVE,
        WAITING,
        TERMINAL
    }

    private record ActiveTiming(long accumulatedNanos, long activeStartNanos) {
        /** Creates a timing holder, active now when {@code startNanos >= 0}. */
        static ActiveTiming started(long nowNanos) {
            return new ActiveTiming(0L, nowNanos);
        }

        /** Creates a timing holder that is currently paused. */
        static ActiveTiming paused() {
            return new ActiveTiming(0L, -1L);
        }

        /** Adds active elapsed time and pauses this timing holder. */
        ActiveTiming pause(long nowNanos) {
            if (activeStartNanos < 0L) {
                return this;
            }
            long elapsed = elapsedNanos(activeStartNanos, nowNanos);
            return new ActiveTiming(addNonNegative(accumulatedNanos, elapsed), -1L);
        }

        /** Resumes a paused timing holder without resetting accumulated time. */
        ActiveTiming resume(long nowNanos) {
            if (activeStartNanos >= 0L) {
                return this;
            }
            return new ActiveTiming(accumulatedNanos, nowNanos);
        }

        /** Computes the final accumulated duration and pauses the holder. */
        Duration finish(long nowNanos) {
            return Duration.ofNanos(pause(nowNanos).accumulatedNanos);
        }
    }

    private record PendingModelCall(String provider, String api, String model) {
    }

    private record ToolStart(String toolName, long startNanos) {
    }

    /** Composite key isolating creation timestamps when distinct batches reuse item IDs. */
    private record SuspensionKey(String batchId, String itemId) {
    }

    private final MicrometerAgentMetrics metrics;
    private final MicrometerAgentObservation.RunObservation observationSession;
    private final LongSupplier nanoClock;
    private final Clock wallClock;
    private final AtomicReference<LifecycleState> state =
            new AtomicReference<>(LifecycleState.INIT);
    private final Object timingLock = new Object();
    private final Object costLock = new Object();

    private ActiveTiming runTiming = ActiveTiming.paused();
    private final Map<Integer, ActiveTiming> turnTimings = new HashMap<>();
    private MoneyAmount lastEstimatedCost;

    private final ConcurrentHashMap<String, ToolStart> toolStarts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingModelCall> modelCalls =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<SuspensionKey, Instant> suspensionCreatedAt =
            new ConcurrentHashMap<>();

    /**
     * Creates a subscriber using the system monotonic and wall clocks.
     *
     * @param metrics metric facade, may be {@code null} only in defensive tests
     * @param observations observation facade, may be {@code null} only in defensive tests
     */
    public RunEventSubscriber(
            MicrometerAgentMetrics metrics,
            MicrometerAgentObservation observations) {
        this(metrics, observations, System::nanoTime, Clock.systemUTC());
    }

    /**
     * Creates a subscriber with injectable clocks so lifecycle timing can be verified
     * deterministically without sleeping in tests.
     */
    public RunEventSubscriber(
            MicrometerAgentMetrics metrics,
            MicrometerAgentObservation observations,
            LongSupplier nanoClock,
            Clock wallClock) {
        this.metrics = metrics;
        this.observationSession = observations == null ? null : observations.newRunObservation();
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
        this.wallClock = wallClock == null ? Clock.systemUTC() : wallClock;
    }

    /** Returns the current atomic lifecycle state for focused diagnostics and tests. */
    public String lifecycleState() {
        return state.get().name();
    }

    /** Dispatches one sequenced event with absolute fault isolation around every operation. */
    @Override
    public void onEvent(SequencedEvent<AgentEvent> sequenced) {
        try {
            if (sequenced == null || sequenced.event() == null) {
                return;
            }
            switch (sequenced.event()) {
                case AgentEvent.RunStarted ignored -> handleRunStarted();
                case AgentEvent.TurnStarted started -> handleTurnStarted(started.turnIndex());
                case AgentEvent.ModelCallStarted started -> handleModelCallStarted(started);
                case AgentEvent.ModelCallEnded ended -> handleModelCallEnded(ended);
                case AgentEvent.MessageStart ignored -> {
                }
                case AgentEvent.MessageDelta ignored -> {
                }
                case AgentEvent.MessageEnd ignored -> {
                }
                case AgentEvent.DraftReset reset -> handleDraftReset(reset);
                case AgentEvent.ToolExecutionStart started -> handleToolStarted(started);
                case AgentEvent.ToolExecutionUpdate ignored -> {
                }
                case AgentEvent.ToolExecutionEnd ended -> handleToolEnded(ended);
                case AgentEvent.ToolOutcomeUnknown unknown -> handleToolOutcomeUnknown(unknown);
                case AgentEvent.ToolOutcomeResolved resolved -> handleToolOutcomeResolved(resolved);
                case AgentEvent.ContextUsageUpdated updated -> handleContextUsageUpdated(updated);
                case AgentEvent.ContextCompactionStarted started ->
                        handleContextCompactionStarted(started);
                case AgentEvent.ContextCompactionEnded ended ->
                        handleContextCompactionEnded(ended);
                case AgentEvent.SuspensionOpened opened -> handleSuspensionOpened(opened);
                case AgentEvent.SuspensionItemResolved resolved ->
                        handleSuspensionItemResolved(resolved);
                case AgentEvent.RunSuspended ignored -> handleRunSuspended();
                case AgentEvent.RunResumed ignored -> handleRunResumed();
                case AgentEvent.BudgetUpdated updated -> handleBudgetUpdated(updated);
                case AgentEvent.LoopGuardTriggered triggered -> handleLoopGuardTriggered(triggered);
                case AgentEvent.OutputCorrectionRequested correction ->
                        handleOutputCorrection(correction);
                case AgentEvent.SubRunEnded ended -> handleSubRunEnded(ended);
                case AgentEvent.TurnEnd ended -> handleTurnEnded(ended.turnIndex());
                case AgentEvent.RunCompleted completed -> handleRunCompleted(completed);
                case AgentEvent.RunFailed failed -> handleRunFailed(failed);
                default -> {
                }
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to process Ja observability event", failure);
        }
    }

    /** Marks the run stream abnormal without leaking the throwable or its message. */
    @Override
    public void onError(Throwable error) {
        try {
            finishTerminal("error");
        } catch (Throwable failure) {
            LOGGER.debug("Failed to process Ja observability error callback", failure);
        }
    }

    /** Closes any still-open lifecycle state if the stream ends without an explicit terminal event. */
    @Override
    public void onComplete() {
        try {
            finishTerminal("other");
        } catch (Throwable failure) {
            LOGGER.debug("Failed to process Ja observability completion callback", failure);
        }
    }

    /**
     * Explicit detached-observer cleanup for shutdown paths that unsubscribe without a terminal event.
     *
     * <p>Releases whichever active/waiting gauge slot this subscriber still owns exactly once, so
     * detaching a suspended or restored run during runtime shutdown never leaves elevated gauges.
     */
    public void detach() {
        close();
    }

    /** Releases any gauge slot still owned by a detached subscription and closes open observations. */
    @Override
    public void close() {
        try {
            releaseOnDetach();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to detach Ja observability run subscriber", failure);
        }
    }

    /** Transitions INIT -> ACTIVE once and records the active run start. */
    private void handleRunStarted() {
        if (!state.compareAndSet(LifecycleState.INIT, LifecycleState.ACTIVE)) {
            return;
        }
        try {
            long now = nanoClock.getAsLong();
            synchronized (timingLock) {
                runTiming = ActiveTiming.started(now);
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to start Ja run timing", failure);
        }
        if (metrics != null) {
            metrics.activateRun();
        }
        if (observationSession != null) {
            observationSession.onRunStarted();
        }
    }

    /** Transitions ACTIVE -> WAITING once, moving the gauge and pausing active timing. */
    private void handleRunSuspended() {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (!state.compareAndSet(LifecycleState.ACTIVE, LifecycleState.WAITING)) {
            return;
        }
        if (metrics != null) {
            metrics.suspendRun();
        }
        pauseActiveTiming();
        if (observationSession != null) {
            observationSession.onSuspended();
        }
    }

    /**
     * Transitions into ACTIVE from WAITING (normal resume) or INIT (restored run after restart).
     *
     * <p>A restored run's new subscriber never saw RunStarted/RunSuspended, so RunResumed must
     * acquire exactly one active slot without touching the waiting gauge; only a real WAITING state
     * may decrement waitingRuns.
     */
    private void handleRunResumed() {
        while (true) {
            LifecycleState current = state.get();
            if (current == LifecycleState.TERMINAL || current == LifecycleState.ACTIVE) {
                return;
            }
            if (!state.compareAndSet(current, LifecycleState.ACTIVE)) {
                continue;
            }
            if (current == LifecycleState.WAITING) {
                if (metrics != null) {
                    metrics.resumeRun();
                }
                resumeActiveTiming();
                if (observationSession != null) {
                    observationSession.onResumed();
                }
            } else {
                try {
                    long now = nanoClock.getAsLong();
                    synchronized (timingLock) {
                        runTiming = ActiveTiming.started(now);
                    }
                } catch (Throwable failure) {
                    LOGGER.debug("Failed to start restored Ja run timing", failure);
                }
                if (metrics != null) {
                    metrics.activateRun();
                }
                if (observationSession != null) {
                    observationSession.onRunStarted();
                }
            }
            return;
        }
    }

    /** Completes a run using the terminal state carried by its result. */
    private void handleRunCompleted(AgentEvent.RunCompleted completed) {
        AgentResult<?> result = completed.result();
        String outcome;
        if (result == null) {
            outcome = "success";
        } else if (result.state() == RunState.CANCELLED) {
            outcome = "cancelled";
        } else if (result.state() == RunState.FAILED) {
            outcome = "error";
        } else if (result.state() == RunState.COMPLETED) {
            outcome = "success";
        } else {
            outcome = "other";
        }
        finishTerminal(outcome);
    }

    /** Completes a failed or cancelled run using its declared terminal state. */
    private void handleRunFailed(AgentEvent.RunFailed failed) {
        String outcome = failed.terminalState() == RunState.CANCELLED ? "cancelled" : "error";
        finishTerminal(outcome);
    }

    /** Starts timing and a child observation for one turn. */
    private void handleTurnStarted(int turnIndex) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        long now = nanoClock.getAsLong();
        synchronized (timingLock) {
            if (turnTimings.containsKey(turnIndex)) {
                return;
            }
            if (state.get() == LifecycleState.ACTIVE) {
                turnTimings.put(turnIndex, ActiveTiming.started(now));
            } else {
                turnTimings.put(turnIndex, ActiveTiming.paused());
            }
        }
        if (observationSession != null) {
            observationSession.onTurnStarted(turnIndex);
        }
    }

    /** Records a successful turn and removes its timing state. */
    private void handleTurnEnded(int turnIndex) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        ActiveTiming timing;
        synchronized (timingLock) {
            timing = turnTimings.remove(turnIndex);
        }
        if (timing == null) {
            return;
        }
        Duration duration = timing.finish(nanoClock.getAsLong());
        if (metrics != null) {
            metrics.recordTurn("success", duration);
        }
        if (observationSession != null) {
            observationSession.onTurnEnded(turnIndex, "success");
        }
    }

    /** Stores model call route identity keyed by {@code attemptId} and opens its observation. */
    private void handleModelCallStarted(AgentEvent.ModelCallStarted started) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        ModelRef model = started.model();
        String key = started.attemptId();
        modelCalls.put(key, new PendingModelCall(model.provider(), model.api(), model.model()));
        if (observationSession != null) {
            observationSession.onModelStarted(key, model.provider(), model.api(), model.model());
        }
    }

    /**
     * Records model call metrics and six independent token counters, then closes its observation
     * with OTel {@code gen_ai.*} finish reason and span-only usage attributes.
     */
    private void handleModelCallEnded(AgentEvent.ModelCallEnded ended) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        String key = ended.attemptId();
        PendingModelCall pending = modelCalls.remove(key);
        ModelRef model = ended.model();
        String provider = model != null
                ? model.provider()
                : (pending == null ? "other" : pending.provider());
        String api = model != null
                ? model.api()
                : (pending == null ? "other" : pending.api());
        String outcome = deriveModelOutcome(ended);
        if (metrics != null) {
            metrics.recordModelCall(provider, api, outcome, ended.duration(), ended.usage());
        }
        if (observationSession != null) {
            observationSession.onModelEnded(key, outcome, ended.stopReason(), ended.usage());
        }
    }

    /** Records a draft reset and closes any superseded open model attempt observation cleanly. */
    private void handleDraftReset(AgentEvent.DraftReset reset) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        modelCalls.remove(reset.oldAttemptId());
        if (observationSession != null) {
            observationSession.onModelEnded(reset.oldAttemptId(), "cancelled", null, null);
        }
        if (metrics != null) {
            metrics.recordDraftReset(reset.reason());
        }
    }

    /** Tracks a tool call start by its toolCallId and opens its child observation. */
    private void handleToolStarted(AgentEvent.ToolExecutionStart started) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        long now = nanoClock.getAsLong();
        toolStarts.putIfAbsent(started.toolCallId(), new ToolStart(started.toolName(), now));
        if (observationSession != null) {
            observationSession.onToolStarted(started.toolCallId(), started.toolName());
        }
    }

    /** Records a tool call outcome and duration derived from its tracked start instant. */
    private void handleToolEnded(AgentEvent.ToolExecutionEnd ended) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        ToolStart started = toolStarts.remove(ended.toolCallId());
        Duration elapsed = started == null
                ? Duration.ZERO
                : Duration.ofNanos(elapsedNanos(started.startNanos(), nanoClock.getAsLong()));
        Duration reported = ended.result().duration();
        Duration measured = reported != null && reported.compareTo(elapsed) > 0
                ? reported
                : elapsed;
        String outcome = ended.result().isError() ? "error" : "success";
        if (metrics != null) {
            metrics.recordToolCall(ended.toolName(), outcome, measured);
        }
        if (observationSession != null) {
            observationSession.onToolEnded(ended.toolCallId(), outcome);
        }
    }

    /** Records an unknown tool outcome and closes any dangling open tool observation. */
    private void handleToolOutcomeUnknown(AgentEvent.ToolOutcomeUnknown unknown) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        toolStarts.remove(unknown.toolCallId());
        if (metrics != null) {
            metrics.recordToolOutcomeUnknown(unknown.toolName());
        }
        if (observationSession != null) {
            observationSession.onToolEnded(unknown.toolCallId(), "other");
        }
    }

    /** Records an operator resolution of a previously unknown tool outcome. */
    private void handleToolOutcomeResolved(AgentEvent.ToolOutcomeResolved resolved) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (metrics != null) {
            metrics.recordToolOutcomeResolved(resolved.disposition());
        }
    }

    /** Counts each newly opened suspension item and remembers creation time for wait timing. */
    private void handleSuspensionOpened(AgentEvent.SuspensionOpened opened) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        SuspensionBatch batch = opened.batch();
        Instant createdAt = batch.createdAt();
        SuspensionKind firstKind = null;
        boolean mixedKinds = false;
        for (SuspensionItem item : batch.items()) {
            SuspensionKind kind = item.kind();
            if (firstKind == null) {
                firstKind = kind;
            } else if (firstKind != kind) {
                mixedKinds = true;
            }
            Instant previous = suspensionCreatedAt.putIfAbsent(
                    new SuspensionKey(batch.batchId(), item.itemId()), createdAt);
            if (previous == null && metrics != null) {
                String approvalTool = item.request() instanceof ApprovalRequest req
                        ? req.toolName()
                        : null;
                metrics.recordSuspensionOpened(kind, approvalTool);
            }
        }
        if (observationSession != null) {
            String kindTag = mixedKinds
                    ? "mixed"
                    : (firstKind == null ? "other" : firstKind.name().toLowerCase(Locale.ROOT));
            observationSession.onSuspensionOpened(kindTag);
        }
    }

    /**
     * Records suspension item resolution decision and wait duration using batch creation time.
     *
     * <p>When the subscriber did not observe {@link AgentEvent.SuspensionOpened} (for example after
     * a restart, since {@link SuspensionItem} and {@link AgentEvent.SuspensionItemResolved} do not
     * carry the owning batch's {@code createdAt}), falls back safely to {@link Duration#ZERO} so
     * {@code APPROVAL_RESOLVED} and {@code APPROVAL_WAIT_DURATION} are still recorded.
     */
    private void handleSuspensionItemResolved(AgentEvent.SuspensionItemResolved resolved) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        SuspensionItem item = resolved.item();
        if (item == null) {
            return;
        }
        Instant created = suspensionCreatedAt.remove(
                new SuspensionKey(resolved.batchId(), item.itemId()));
        Duration wait = Duration.ZERO;
        if (created != null) {
            Instant resolvedAt = item.decidedAt() != null
                    ? item.decidedAt()
                    : Instant.now(wallClock);
            Duration measured = Duration.between(created, resolvedAt);
            if (!measured.isNegative()) {
                wait = measured;
            }
        }
        if (metrics != null) {
            metrics.recordSuspensionItemResolved(item, wait);
        }
    }

    /**
     * Records budget updates and non-negative incremental estimated cost deltas so repeated
     * cumulative {@link RunAccounting} snapshots never double-count spend.
     */
    private void handleBudgetUpdated(AgentEvent.BudgetUpdated updated) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        RunAccounting accounting = updated.accounting();
        if (accounting == null || metrics == null) {
            return;
        }
        MoneyAmount currentCost = accounting.estimatedCost();
        String currency = null;
        BigDecimal costDelta = null;
        if (currentCost != null) {
            currency = currentCost.currency();
            synchronized (costLock) {
                if (lastEstimatedCost == null || !currency.equals(lastEstimatedCost.currency())) {
                    costDelta = currentCost.amount();
                    lastEstimatedCost = currentCost;
                } else {
                    BigDecimal diff = currentCost.amount().subtract(lastEstimatedCost.amount());
                    if (diff.signum() > 0) {
                        costDelta = diff;
                        lastEstimatedCost = currentCost;
                    } else {
                        costDelta = BigDecimal.ZERO;
                    }
                }
            }
        }
        metrics.recordBudgetUpdated(accounting.unknownUsagePresent(), currency, costDelta);
    }

    /** Records one {@code LoopGuard} intervention using only its bounded action label. */
    private void handleLoopGuardTriggered(AgentEvent.LoopGuardTriggered triggered) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (metrics != null) {
            metrics.recordLoopGuardTriggered(triggered.action());
        }
    }

    /** Records one context utilization snapshot grouped by its estimate source. */
    private void handleContextUsageUpdated(AgentEvent.ContextUsageUpdated updated) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        ContextUsage usage = updated.usage();
        if (usage == null || metrics == null) {
            return;
        }
        metrics.recordContextUsage(usage.source().name(), usage.utilizationRatio());
    }

    /** Opens a compaction observation span for the triggered attempt. */
    private void handleContextCompactionStarted(AgentEvent.ContextCompactionStarted started) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (observationSession != null) {
            observationSession.onCompactionStarted(started.trigger().name());
        }
    }

    /**
     * Records compaction metrics and closes the compaction Observation for all four terminal
     * statuses ({@code APPLIED}, {@code SKIPPED}, {@code FAILED}, {@code CANCELLED}).
     *
     * <p>Duration and consumed summary tokens are recorded on every status so skipped attempts with
     * model summarization cost never leak tokens or leave observations open.
     */
    private void handleContextCompactionEnded(AgentEvent.ContextCompactionEnded ended) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        CompactionOutcome outcome = ended.outcome();
        CompactionStatus status = outcome.status();
        CompactionPayload payload = outcome.payload();
        CompactionDetails details = payload == null ? null : payload.details();
        String trigger = details != null && details.trigger() != null
                ? details.trigger()
                : ended.trigger().name();
        String strategy = details == null ? null : details.strategy();
        long tokensBefore = payload == null ? 0L : payload.tokensBefore();
        long tokensAfter = payload == null ? 0L : payload.tokensAfter();
        Duration duration = outcome.duration();
        Usage summaryUsage = outcome.summaryUsage();
        if (metrics != null) {
            metrics.recordCompactionEnded(
                    trigger, strategy, status, tokensBefore, tokensAfter, duration, summaryUsage);
        }
        if (observationSession != null) {
            observationSession.onCompactionEnded(trigger, strategy, status, outcome.reason());
        }
    }

    /** Records one structured-output correction request without leaking {@code contractId}. */
    private void handleOutputCorrection(AgentEvent.OutputCorrectionRequested correction) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (metrics != null) {
            metrics.recordOutputCorrection(null, correction.reason());
        }
    }

    /** Records one completed child run outcome without leaking child identities or error codes. */
    private void handleSubRunEnded(AgentEvent.SubRunEnded ended) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (metrics != null) {
            metrics.recordSubRun(ended.terminalState().name());
        }
    }

    /**
     * Performs the guarded detach transition into TERMINAL without recording a terminal run outcome.
     *
     * <p>Shutdown detaches a subscription rather than completing the logical run, so the active or
     * waiting gauge increment owned by this subscriber is released while open observations are closed.
     */
    private void releaseOnDetach() {
        LifecycleState previous;
        while (true) {
            LifecycleState current = state.get();
            if (current == LifecycleState.TERMINAL) {
                return;
            }
            if (state.compareAndSet(current, LifecycleState.TERMINAL)) {
                previous = current;
                break;
            }
        }
        if (previous == LifecycleState.ACTIVE && metrics != null) {
            metrics.completeActiveRun();
        } else if (previous == LifecycleState.WAITING && metrics != null) {
            metrics.completeWaitingRun();
        }
        synchronized (timingLock) {
            turnTimings.clear();
        }
        toolStarts.clear();
        modelCalls.clear();
        suspensionCreatedAt.clear();
        if (observationSession != null) {
            observationSession.onTerminal("other");
        }
    }

    /**
     * Performs the single guarded transition into TERMINAL, releases the gauge exactly once,
     * finishes active timers, closes any open observations, and records the terminal run metrics.
     */
    private void finishTerminal(String outcome) {
        LifecycleState previous;
        while (true) {
            LifecycleState current = state.get();
            if (current == LifecycleState.TERMINAL) {
                return;
            }
            if (state.compareAndSet(current, LifecycleState.TERMINAL)) {
                previous = current;
                break;
            }
        }
        if (previous == LifecycleState.INIT) {
            // No run ever started, so there is no run outcome to record and no gauge to release.
            synchronized (timingLock) {
                turnTimings.clear();
            }
            toolStarts.clear();
            modelCalls.clear();
            suspensionCreatedAt.clear();
            if (observationSession != null) {
                observationSession.onTerminal(outcome);
            }
            return;
        }
        if (previous == LifecycleState.ACTIVE && metrics != null) {
            metrics.completeActiveRun();
        } else if (previous == LifecycleState.WAITING && metrics != null) {
            metrics.completeWaitingRun();
        }

        long now = nanoClock.getAsLong();
        Duration runDuration;
        List<Integer> openTurnIndexes = new ArrayList<>();
        List<Duration> openTurnDurations = new ArrayList<>();
        synchronized (timingLock) {
            runDuration = runTiming.finish(now);
            for (Map.Entry<Integer, ActiveTiming> entry : turnTimings.entrySet()) {
                openTurnIndexes.add(entry.getKey());
                openTurnDurations.add(entry.getValue().finish(now));
            }
            turnTimings.clear();
        }
        for (int index = 0; index < openTurnIndexes.size(); index++) {
            int turnIndex = openTurnIndexes.get(index);
            if (metrics != null) {
                metrics.recordTurn(outcome, openTurnDurations.get(index));
            }
            if (observationSession != null) {
                observationSession.onTurnEnded(turnIndex, outcome);
            }
        }

        List<Map.Entry<String, ToolStart>> openTools = new ArrayList<>(toolStarts.entrySet());
        toolStarts.clear();
        for (Map.Entry<String, ToolStart> entry : openTools) {
            ToolStart tool = entry.getValue();
            Duration measured = Duration.ofNanos(elapsedNanos(tool.startNanos(), now));
            if (metrics != null) {
                metrics.recordToolCall(tool.toolName(), outcome, measured);
            }
            if (observationSession != null) {
                observationSession.onToolEnded(entry.getKey(), outcome);
            }
        }
        modelCalls.clear();
        suspensionCreatedAt.clear();

        if (metrics != null) {
            metrics.recordRun(outcome, runDuration);
        }
        if (observationSession != null) {
            observationSession.onTerminal(outcome);
        }
    }

    /** Pauses the run and all active turn timers while the run waits on a suspension batch. */
    private void pauseActiveTiming() {
        try {
            long now = nanoClock.getAsLong();
            synchronized (timingLock) {
                runTiming = runTiming.pause(now);
                for (Map.Entry<Integer, ActiveTiming> entry : turnTimings.entrySet()) {
                    entry.setValue(entry.getValue().pause(now));
                }
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to pause Ja active timing", failure);
        }
    }

    /** Resumes paused run and turn timers when a suspended run continues. */
    private void resumeActiveTiming() {
        try {
            long now = nanoClock.getAsLong();
            synchronized (timingLock) {
                runTiming = runTiming.resume(now);
                for (Map.Entry<Integer, ActiveTiming> entry : turnTimings.entrySet()) {
                    entry.setValue(entry.getValue().resume(now));
                }
            }
        } catch (Throwable failure) {
            LOGGER.debug("Failed to resume Ja active timing", failure);
        }
    }

    /** Derives a bounded model-call outcome from explicit failure or stop reason. */
    private static String deriveModelOutcome(AgentEvent.ModelCallEnded ended) {
        if (ended.error() != null) {
            return "error";
        }
        String stopReason = ended.stopReason();
        if (stopReason == null || stopReason.isBlank()) {
            return "success";
        }
        String normalized = stopReason.trim().toLowerCase(Locale.ROOT);
        if (normalized.contains("abort") || normalized.contains("cancel")) {
            return "cancelled";
        }
        if (normalized.contains("error") || normalized.contains("fail")) {
            return "error";
        }
        return "success";
    }

    /** Returns bounded monotonic elapsed nanoseconds for a start/now pair. */
    private static long elapsedNanos(long startNanos, long nowNanos) {
        if (nowNanos <= startNanos) {
            return 0L;
        }
        long elapsed = nowNanos - startNanos;
        return elapsed < 0L ? Long.MAX_VALUE : elapsed;
    }

    /** Adds non-negative elapsed nanoseconds with saturation instead of overflow. */
    private static long addNonNegative(long accumulated, long delta) {
        if (delta <= 0L) {
            return accumulated;
        }
        if (Long.MAX_VALUE - accumulated < delta) {
            return Long.MAX_VALUE;
        }
        return accumulated + delta;
    }
}
