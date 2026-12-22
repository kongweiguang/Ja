/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability.application;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalRequest;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.CompactionDetails;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentMetrics;
import io.github.kongweiguang.ja.observability.infrastructure.MicrometerAgentObservation;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-run lifecycle subscriber translating {@link AgentEvent} values into low-cardinality metrics
 * and explicit-parent Observation spans.
 *
 * <p>The subscriber owns an atomic per-run state machine ({@code INIT -> ACTIVE <-> WAITING ->
 * TERMINAL}). Gauge adjustments happen only on successful compare-and-set transitions, so duplicate,
 * late, or terminal callbacks can never decrement the same run twice or drive a gauge negative.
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

    private final MicrometerAgentMetrics metrics;
    private final MicrometerAgentObservation.RunObservation observationSession;
    private final LongSupplier nanoClock;
    private final Clock wallClock;
    private final AtomicReference<LifecycleState> state =
            new AtomicReference<>(LifecycleState.INIT);
    private final Object timingLock = new Object();

    private ActiveTiming runTiming = ActiveTiming.paused();
    private final Map<Integer, ActiveTiming> turnTimings = new HashMap<>();

    private final ConcurrentHashMap<String, ToolStart> toolStarts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingModelCall> modelCalls =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Instant> approvalCreatedAt =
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
            AgentEvent event = sequenced.event();
            if (event instanceof AgentEvent.RunStarted) {
                handleRunStarted();
            } else if (event instanceof AgentEvent.RunCompleted completed) {
                handleRunCompleted(completed);
            } else if (event instanceof AgentEvent.RunFailed failed) {
                handleRunFailed(failed);
            } else if (event instanceof AgentEvent.RunSuspended) {
                handleRunSuspended();
            } else if (event instanceof AgentEvent.RunResumed) {
                handleRunResumed();
            } else if (event instanceof AgentEvent.TurnStarted started) {
                handleTurnStarted(started.turnIndex());
            } else if (event instanceof AgentEvent.TurnEnd ended) {
                handleTurnEnded(ended.turnIndex());
            } else if (event instanceof AgentEvent.ModelCallStarted started) {
                handleModelCallStarted(started);
            } else if (event instanceof AgentEvent.ModelCallEnded ended) {
                handleModelCallEnded(ended);
            } else if (event instanceof AgentEvent.ToolExecutionStart started) {
                handleToolStarted(started);
            } else if (event instanceof AgentEvent.ToolExecutionEnd ended) {
                handleToolEnded(ended);
            } else if (event instanceof AgentEvent.ApprovalRequested requested) {
                handleApprovalRequested(requested);
            } else if (event instanceof AgentEvent.ApprovalResolved resolved) {
                handleApprovalResolved(resolved);
            } else if (event instanceof AgentEvent.ContextUsageUpdated updated) {
                handleContextUsageUpdated(updated);
            } else if (event instanceof AgentEvent.ContextCompactionStarted started) {
                handleContextCompactionStarted(started);
            } else if (event instanceof AgentEvent.ContextCompacted compacted) {
                handleContextCompacted(compacted);
            } else if (event instanceof AgentEvent.ContextCompactionFailed failed) {
                handleContextCompactionFailed(failed);
            } else if (event instanceof AgentEvent.OutputCorrectionRequested correction) {
                handleOutputCorrection(correction);
            } else if (event instanceof AgentEvent.SubRunEnded ended) {
                handleSubRunEnded(ended);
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
        AgentResult result = completed.result();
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

    /** Stores model call route identity and opens its child observation. */
    private void handleModelCallStarted(AgentEvent.ModelCallStarted started) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        String key = modelKey(started.turnIndex(), started.attempt());
        modelCalls.put(
                key,
                new PendingModelCall(started.provider(), started.api(), started.model()));
        if (observationSession != null) {
            observationSession.onModelStarted(
                    key, started.provider(), started.api(), started.model());
        }
    }

    /**
     * Records model call metrics and six independent token counters, then closes its observation.
     * If the start event is missing, low-cardinality route tags fall back to {@code other}.
     */
    private void handleModelCallEnded(AgentEvent.ModelCallEnded ended) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        String key = modelKey(ended.turnIndex(), ended.attempt());
        PendingModelCall pending = modelCalls.remove(key);
        String provider = pending == null ? "other" : pending.provider();
        String api = pending == null ? "other" : pending.api();
        if (metrics != null) {
            metrics.recordModelCall(provider, api, ended.outcome(), ended.duration(), ended.usage());
        }
        if (observationSession != null) {
            observationSession.onModelEnded(key, ended.outcome());
        }
    }

    /** Tracks a tool call start by its toolCallId and opens its child observation. */
    private void handleToolStarted(AgentEvent.ToolExecutionStart started) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        long now = nanoClock.getAsLong();
        toolStarts.putIfAbsent(
                started.toolCallId(), new ToolStart(started.toolName(), now));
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

    /** Counts each newly requested approval and remembers its creation time for wait timing. */
    private void handleApprovalRequested(AgentEvent.ApprovalRequested requested) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        for (ApprovalView view : requested.batch().approvals()) {
            ApprovalRequest request = view.request();
            Instant previous = approvalCreatedAt.putIfAbsent(
                    request.approvalId(), request.createdAt());
            if (previous == null && metrics != null) {
                metrics.recordApprovalRequested(request.toolName());
            }
        }
        if (observationSession != null) {
            observationSession.onApprovalRequested();
        }
    }

    /** Records approval decision counter and wait duration using the request creation time. */
    private void handleApprovalResolved(AgentEvent.ApprovalResolved resolved) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        ApprovalView view = resolved.approval();
        ApprovalRequest request = view.request();
        Instant created =
                approvalCreatedAt.remove(request.approvalId());
        if (created == null) {
            created = request.createdAt();
        }
        Instant resolvedAt = view.resolution() != null
                ? view.resolution().decidedAt()
                : Instant.now(wallClock);
        Duration wait = Duration.ZERO;
        if (created != null && resolvedAt != null) {
            Duration measured = Duration.between(created, resolvedAt);
            if (!measured.isNegative()) {
                wait = measured;
            }
        }
        if (metrics != null) {
            metrics.recordApprovalResolved(view, wait);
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
     * Records an applied compaction boundary, tolerating legacy payloads whose {@code details} are
     * absent by collapsing trigger and strategy to {@code unknown} and skipping the duration timer.
     */
    private void handleContextCompacted(AgentEvent.ContextCompacted compacted) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        CompactionPayload payload = compacted.compaction();
        if (payload == null) {
            return;
        }
        CompactionDetails details = payload.details();
        String trigger = details == null ? null : details.trigger();
        String strategy = details == null ? null : details.strategy();
        Duration duration = details == null ? null : Duration.ofMillis(details.durationMillis());
        Usage summaryUsage = details == null ? null : details.summaryUsage();
        if (metrics != null) {
            metrics.recordCompactionApplied(
                    trigger,
                    strategy,
                    payload.tokensBefore(),
                    payload.tokensAfter(),
                    duration,
                    summaryUsage);
        }
        if (observationSession != null) {
            observationSession.onCompactionEnded(trigger, strategy, "applied", null);
        }
    }

    /** Records a failed compaction attempt and closes its active observation with recoverability. */
    private void handleContextCompactionFailed(AgentEvent.ContextCompactionFailed failed) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        String trigger = failed.trigger().name();
        if (metrics != null) {
            metrics.recordCompactionFailed(trigger, null);
        }
        if (observationSession != null) {
            observationSession.onCompactionEnded(trigger, null, "failed", failed.recoverable());
        }
    }

    /** Records one structured-output correction attempt with normalized strategy and reason. */
    private void handleOutputCorrection(AgentEvent.OutputCorrectionRequested correction) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (metrics != null) {
            metrics.recordOutputCorrection(correction.strategy(), correction.reason());
        }
    }

    /** Records one completed child run outcome. */
    private void handleSubRunEnded(AgentEvent.SubRunEnded ended) {
        if (state.get() == LifecycleState.TERMINAL) {
            return;
        }
        if (metrics != null) {
            metrics.recordSubRun(ended.outcome());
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
        approvalCreatedAt.clear();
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
            approvalCreatedAt.clear();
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
        approvalCreatedAt.clear();

        if (metrics != null) {
            metrics.recordRun(outcome, runDuration);
        }
        if (observationSession != null) {
            observationSession.onTerminal(outcome);
        }
    }

    /** Pauses the run and all active turn timers while the run waits for approval. */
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

    /** Builds the per-run model call map key without exposing identity data anywhere external. */
    private static String modelKey(int turnIndex, int attempt) {
        return turnIndex + ":" + attempt;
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
