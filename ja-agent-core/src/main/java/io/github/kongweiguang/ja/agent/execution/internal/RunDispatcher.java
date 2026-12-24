/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.RunEventJournal;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.store.SessionStore;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified execution dispatcher centralizing admission, durable startup uncertainty handling,
 * caller-thread trace capture, {@link ExecutionSegment} lifecycle, and post-persist dispatch
 * failure convergence across all run entry points.
 *
 * <p>User-initiated starts acquire bounded blocking run permits <em>before</em> writing to the
 * store so rejected requests leave zero database residual. Recovery scans, READY suspension
 * resumes, and child-run spawns use non-blocking {@link #tryAcquireNonBlockingRunPermit(String)}
 * so single-permit runtimes cannot deadlock parent-child execution and full nodes never waste
 * durable leases.
 *
 * @author kongweiguang
 */
public final class RunDispatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger(RunDispatcher.class);
    private static final int MAX_DIAGNOSTIC_CHARS = 256;

    private final SessionStore sessionStore;
    private final RunExecutionStore runStore;
    private final RunEngine runEngine;
    private final ExecutionAdmissionController admissionController;
    private final ExecutionTraceBridge traceBridge;
    private final ExecutorService executor;
    private final Clock clock;
    private final Runnable onRunPermitReleased;

    /**
     * Creates a dispatcher wired to runtime-scoped execution, admission, tracing, and executor ports.
     *
     * @param sessionStore durable session header store used when finalizing post-persist failures
     * @param runStore durable execution store handling starts, lookups, and failure commits
     * @param runEngine single authoritative execution engine advancing {@link ExecutionSegment}
     * @param admissionController bounded tenant/global admission controller
     * @param traceBridge framework-neutral trace propagation bridge
     * @param executor virtual-thread per-task executor hosting run segments
     * @param clock authoritative clock used for failure timestamps and fence expiry checks
     * @param onRunPermitReleased optional hook triggered after any segment releases its run permit
     *     (used to wake queued child runs after a parent parks or completes)
     */
    public RunDispatcher(
            SessionStore sessionStore,
            RunExecutionStore runStore,
            RunEngine runEngine,
            ExecutionAdmissionController admissionController,
            ExecutionTraceBridge traceBridge,
            ExecutorService executor,
            Clock clock,
            Runnable onRunPermitReleased) {
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore");
        this.runStore = Objects.requireNonNull(runStore, "runStore");
        this.runEngine = Objects.requireNonNull(runEngine, "runEngine");
        this.admissionController = Objects.requireNonNull(admissionController, "admissionController");
        this.traceBridge = traceBridge == null ? ExecutionTraceBridge.noop() : traceBridge;
        this.executor = Objects.requireNonNull(executor, "executor");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.onRunPermitReleased = onRunPermitReleased == null ? () -> {
            // Optional hook omitted.
        } : onRunPermitReleased;
    }

    /**
     * Acquires a bounded blocking tenant/global run permit for user-initiated starts before any
     * durable write so rejected requests leave zero database residual.
     */
    public ExecutionAdmissionController.AdmissionPermit acquireBlockingRunPermit(
            String tenantId, CancellationToken cancellation) {
        return admissionController.acquireRun(tenantId, cancellation);
    }

    /**
     * Attempts a non-blocking run permit acquisition for recovery scans, READY suspension resumes,
     * and child-run spawns.
     */
    public Optional<ExecutionAdmissionController.AdmissionPermit> tryAcquireNonBlockingRunPermit(
            String tenantId) {
        return admissionController.tryAcquireRun(tenantId);
    }

    /**
     * Captures the active {@link TraceContext} on the caller thread before submitting work to a
     * virtual thread.
     */
    public TraceContext captureTraceContext() {
        try {
            TraceContext captured = traceBridge.capture();
            return captured == null ? TraceContext.empty() : captured;
        } catch (RuntimeException error) {
            LOGGER.debug("Failed capturing trace context on caller thread: {}", safeMessage(error));
            return TraceContext.empty();
        }
    }

    /**
     * Persists a {@link StartRunCommand} while classifying ambiguous post-write storage failures
     * factually via {@link RunExecutionStore#findOperation}.
     *
     * <p>Deterministic validation and conflict errors propagate directly because no commit could
     * have taken place. Ambiguous IO or timeout failures check the persisted operation binding and
     * either return the committed run on exact fingerprint match or throw
     * {@link JaException#runAdmissionOutcomeUnknown} ({@code C0409}) so callers never blindly retry
     * with a fresh key.
     */
    public CommitResult startRunDurably(StartRunCommand command) {
        Objects.requireNonNull(command, "command");
        try {
            return runStore.start(command);
        } catch (RuntimeException error) {
            if (isDefinitivePreCommitFailure(error)) {
                throw error;
            }
            return reconcileAmbiguousStart(command, error);
        }
    }

    /**
     * Authoritative outcome produced when reconciling a post-persist executor dispatch failure
     * against durable store state so callers never publish a fake local terminal failure.
     */
    public enum DispatchFailureOutcome {
        /** Durable {@code FAILED} terminal state was committed by this failure handler. */
        DURABLY_FAILED,
        /** Durable run record was already in a terminal state before compensation ran. */
        ALREADY_TERMINAL,
        /** Durable run remains non-terminal and eligible for recovery after transient error. */
        RECOVERABLE,
        /** This segment no longer holds an unexpired authoritative execution fence. */
        OWNERSHIP_LOST,
        /** Run or an in-flight tool intent is unresolved or has already started side effects. */
        OUTCOME_UNKNOWN
    }

    /**
     * Authoritative reconciliation report produced when a post-persist executor dispatch fails.
     *
     * @param outcome authoritative durable reconciliation outcome
     * @param compensationCommit committed {@code FinishRun} result when {@code outcome} is
     *     {@link DispatchFailureOutcome#DURABLY_FAILED}, or {@code null} otherwise
     */
    public record DispatchFailureReport(
            DispatchFailureOutcome outcome, CommitResult compensationCommit) {
    }

    /** Callback notified when executor submission fails after durable run admission. */
    @FunctionalInterface
    public interface DispatchFailureHandler {
        /**
         * Handles a post-persist dispatch failure alongside the confirmed durable report.
         *
         * @param segment failed execution segment
         * @param error throwable thrown by executor submission
         * @param report authoritative durable reconciliation outcome and optional compensation commit
         */
        void onDispatchFailure(
                ExecutionSegment segment, Throwable error, DispatchFailureReport report);
    }

    /**
     * Submits {@code segment} onto the shared virtual-thread executor with guaranteed single-release
     * of both permits and factual durable reconciliation on pre-start rejection.
     *
     * <p>The legacy {@code onFailure} callback is invoked only when the durable outcome is
     * {@link DispatchFailureOutcome#DURABLY_FAILED} or
     * {@link DispatchFailureOutcome#ALREADY_TERMINAL} so local state never lies about durable state.
     *
     * @param segment initialized execution segment owning its permits and captured trace context
     * @param postAdvance invoked after {@link RunEngine#advance(ExecutionSegment)} returns normally
     *     (used to converge pre-admission or during-park cancellation)
     * @param onFailure invoked when execution fails unexpectedly or dispatch failure reaches a
     *     confirmed terminal durable state
     * @param onExited invoked during cleanup before segment permits are released
     */
    public void dispatch(
            ExecutionSegment segment,
            Consumer<ExecutionSegment> postAdvance,
            BiConsumer<ExecutionSegment, Throwable> onFailure,
            Consumer<ExecutionSegment> onExited) {
        Objects.requireNonNull(onFailure, "onFailure");
        dispatch(
                segment,
                postAdvance,
                onFailure,
                (failedSegment, error, report) -> {
                    DispatchFailureOutcome outcome = report.outcome();
                    if (outcome == DispatchFailureOutcome.DURABLY_FAILED
                            || outcome == DispatchFailureOutcome.ALREADY_TERMINAL) {
                        onFailure.accept(failedSegment, error);
                    }
                },
                onExited);
    }

    /**
     * Submits {@code segment} onto the shared virtual-thread executor with an explicit
     * {@link DispatchFailureHandler} receiving the authoritative {@link DispatchFailureReport} on
     * post-persist submission rejection.
     *
     * @param segment initialized execution segment owning its permits and captured trace context
     * @param postAdvance invoked after {@link RunEngine#advance(ExecutionSegment)} returns normally
     * @param onExecutionFailure invoked when an unexpected throwable escapes {@link RunEngine#advance}
     * @param onDispatchFailure invoked on pre-start executor rejection with the reconciled report
     * @param onExited invoked during cleanup before segment permits are released
     */
    public void dispatch(
            ExecutionSegment segment,
            Consumer<ExecutionSegment> postAdvance,
            BiConsumer<ExecutionSegment, Throwable> onExecutionFailure,
            DispatchFailureHandler onDispatchFailure,
            Consumer<ExecutionSegment> onExited) {
        Objects.requireNonNull(segment, "segment");
        Objects.requireNonNull(postAdvance, "postAdvance");
        Objects.requireNonNull(onExecutionFailure, "onExecutionFailure");
        Objects.requireNonNull(onDispatchFailure, "onDispatchFailure");
        Objects.requireNonNull(onExited, "onExited");
        try {
            executor.execute(() -> runSegment(segment, postAdvance, onExecutionFailure, onExited));
        } catch (RuntimeException error) {
            boolean hadRunPermit = segment.runPermit() != null;
            RunAccounting carriedAccounting = segment.carriedAccounting() != null
                    ? segment.carriedAccounting()
                    : segment.seededInitialAccounting();
            DispatchFailureReport report = commitPostPersistDispatchFailure(
                    segment.handle().runKey(), segment.fence(), carriedAccounting, error);
            DispatchFailureOutcome outcome = report.outcome();
            try {
                onDispatchFailure.onDispatchFailure(segment, error, report);
            } finally {
                try {
                    onExited.accept(segment);
                } finally {
                    try {
                        segment.close();
                    } finally {
                        try {
                            if (hadRunPermit) {
                                notifyRunPermitReleased();
                            }
                        } finally {
                            segment.completeAfterExit();
                        }
                    }
                }
            }
            if (outcome == DispatchFailureOutcome.DURABLY_FAILED
                    || outcome == DispatchFailureOutcome.ALREADY_TERMINAL) {
                throw error;
            }
            throw JaException.runAdmissionOutcomeUnknown(
                    "Post-persist dispatch failed with unresolved durable outcome ("
                            + outcome + ") for run '" + segment.handle().runKey().runId()
                            + "'; reconcile before retrying",
                    error);
        }
    }

    /**
     * Notifies any pending non-blocking waiters (such as deferred child runs under
     * {@code maxGlobalConcurrentRuns=1}) after a run permit returns to the pool.
     */
    public void notifyRunPermitReleased() {
        try {
            onRunPermitReleased.run();
        } catch (RuntimeException error) {
            LOGGER.debug("Run-permit release listener failed: {}", safeMessage(error));
        }
    }

    /** Executes one submitted segment under its captured trace scope and guaranteed cleanup. */
    private void runSegment(
            ExecutionSegment segment,
            Consumer<ExecutionSegment> postAdvance,
            BiConsumer<ExecutionSegment, Throwable> onFailure,
            Consumer<ExecutionSegment> onExited) {
        boolean hadRunPermit = segment.runPermit() != null;
        try (TraceScope ignored = activateTrace(segment.traceContext())) {
            segment.markDispatcherManaged();
            runEngine.advance(segment);
            postAdvance.accept(segment);
        } catch (Throwable error) {
            onFailure.accept(segment, error);
        } finally {
            try {
                onExited.accept(segment);
            } finally {
                try {
                    segment.close();
                } finally {
                    try {
                        if (hadRunPermit) {
                            notifyRunPermitReleased();
                        }
                    } finally {
                        segment.completeAfterExit();
                    }
                }
            }
        }
    }

    /**
     * Activates captured trace context safely so a misbehaving trace bridge cannot abort run
     * execution.
     */
    private TraceScope activateTrace(TraceContext context) {
        if (context == null || context.isEmpty()) {
            return TraceScope.NOOP;
        }
        try {
            TraceScope scope = traceBridge.activate(context);
            return scope == null ? TraceScope.NOOP : scope;
        } catch (RuntimeException error) {
            LOGGER.debug("Failed activating trace context on worker thread: {}", safeMessage(error));
            return TraceScope.NOOP;
        }
    }

    /**
     * Commits durable {@code FAILED} after an executor rejection only when this segment still owns
     * the unexpired fence and no tool side effect has started, returning an explicit report carrying
     * the outcome and (when committed) the {@link CommitResult} so callers never publish a fake
     * local terminal result or lose the committed journal cursor.
     */
    private DispatchFailureReport commitPostPersistDispatchFailure(
            RunKey runKey, ExecutionFence fence, RunAccounting carriedAccounting, Throwable error) {
        try {
            Optional<StoredRun> storedOpt = runStore.findRun(runKey);
            if (storedOpt.isEmpty()) {
                return new DispatchFailureReport(DispatchFailureOutcome.RECOVERABLE, null);
            }
            StoredRun stored = storedOpt.get();
            if (stored.state().isTerminal()) {
                return new DispatchFailureReport(DispatchFailureOutcome.ALREADY_TERMINAL, null);
            }
            if (stored.state() == RunState.OUTCOME_UNKNOWN) {
                return new DispatchFailureReport(DispatchFailureOutcome.OUTCOME_UNKNOWN, null);
            }
            Instant now = clock.instant();
            if (fence == null
                    || stored.fence() == null
                    || !stored.fence().matches(fence.ownerId(), fence.generation())
                    || stored.fence().isExpiredAt(now)) {
                return new DispatchFailureReport(DispatchFailureOutcome.OWNERSHIP_LOST, null);
            }
            RunCheckpoint checkpoint = runStore.findCheckpoint(runKey).orElse(null);
            if (checkpoint != null && checkpoint.batchId() != null) {
                for (ToolIntent intent : runStore.findIntents(runKey, checkpoint.batchId())) {
                    if (intent.state() != ToolIntentState.PREPARED
                            && intent.state() != ToolIntentState.REJECTED
                            && intent.state() != ToolIntentState.CANCELLED) {
                        return new DispatchFailureReport(DispatchFailureOutcome.OUTCOME_UNKNOWN, null);
                    }
                }
            }
            Optional<SessionSnapshot> headerOpt = sessionStore.find(runKey.sessionKey());
            if (headerOpt.isEmpty()) {
                return new DispatchFailureReport(DispatchFailureOutcome.RECOVERABLE, null);
            }
            String errorCode = error instanceof RejectedExecutionException
                    ? JaErrorCode.EXECUTION_REJECTED.code()
                    : JaErrorCode.INTERNAL_ERROR.code();
            String safeReason = safeMessage(error);
            JsonObject terminalResultJson = RunTransitionRules.terminalizeManualCompactionMetadata(
                    stored.terminalResultJson(), RunState.FAILED, safeReason, false);
            RunAccounting terminalAccounting =
                    ExecutionSegment.mergeCarriedAccounting(stored.accounting(), carriedAccounting);
            StoredRun terminal = new StoredRun(
                    runKey,
                    RunState.FAILED,
                    ExecutionPhase.FINALIZE_RUN,
                    Math.addExact(stored.revision(), 1L),
                    null,
                    stored.firstEntryId(),
                    stored.finalEntryId(),
                    stored.profile(),
                    terminalAccounting,
                    stored.outputContractId(),
                    stored.outputContractFingerprint(),
                    stored.parentSessionId(),
                    stored.parentRunId(),
                    stored.subrunDepth(),
                    errorCode,
                    safeReason,
                    terminalResultJson,
                    stored.createdAt(),
                    now,
                    now,
                    stored.cancellation());
            CommitResult committed = runStore.commit(new RunCommit.FinishRun(
                    runKey,
                    stored.revision(),
                    headerOpt.get().tipEntryId(),
                    stored.fence(),
                    EntryBatch.of(List.of()),
                    terminal,
                    errorCode,
                    safeReason,
                    terminalResultJson,
                    List.of(RunTransitionRules.terminalMilestoneDraft(
                            RunState.FAILED,
                            errorCode,
                            safeReason,
                            "Dispatch failure",
                            null,
                            null))));
            return new DispatchFailureReport(DispatchFailureOutcome.DURABLY_FAILED, committed);
        } catch (SessionConflictException conflict) {
            LOGGER.warn(
                    "Post-persist dispatch failure lost ownership for run {}: {}",
                    runKey.runId(),
                    safeMessage(conflict));
            return new DispatchFailureReport(classifyAfterConflict(runKey), null);
        } catch (RuntimeException commitError) {
            LOGGER.warn(
                    "Failed recording post-persist dispatch failure for run {}: {}",
                    runKey.runId(),
                    safeMessage(commitError));
            return new DispatchFailureReport(DispatchFailureOutcome.RECOVERABLE, null);
        }
    }

    /** Re-reads durable state after a compensating {@code FinishRun} CAS conflict. */
    private DispatchFailureOutcome classifyAfterConflict(RunKey runKey) {
        try {
            Optional<StoredRun> latest = runStore.findRun(runKey);
            if (latest.isEmpty()) {
                return DispatchFailureOutcome.RECOVERABLE;
            }
            if (latest.get().state().isTerminal()) {
                return DispatchFailureOutcome.ALREADY_TERMINAL;
            }
            if (latest.get().state() == RunState.OUTCOME_UNKNOWN) {
                return DispatchFailureOutcome.OUTCOME_UNKNOWN;
            }
            return DispatchFailureOutcome.OWNERSHIP_LOST;
        } catch (RuntimeException readError) {
            LOGGER.debug(
                    "Failed classifying conflict after dispatch failure for run {}: {}",
                    runKey.runId(),
                    safeMessage(readError));
            return DispatchFailureOutcome.RECOVERABLE;
        }
    }

    /** Reconciles an ambiguous {@code start} write failure by inspecting the operation binding. */
    private CommitResult reconcileAmbiguousStart(StartRunCommand command, RuntimeException error) {
        Optional<StoredOperation> existingOp;
        try {
            existingOp = runStore.findOperation(command.sessionKey(), command.operationKey());
        } catch (RuntimeException lookupError) {
            JaException unknown = JaException.runAdmissionOutcomeUnknown(
                    "Run start transaction outcome is unknown for operationKey '"
                            + command.operationKey() + "'; reconcile before retrying",
                    error);
            unknown.addSuppressed(lookupError);
            throw unknown;
        }
        if (existingOp.isPresent()) {
            StoredOperation bound = existingOp.get();
            if (!bound.requestFingerprint().equals(command.requestFingerprint())) {
                throw new SessionConflictException(
                        command.sessionKey().sessionId(),
                        "Operation key '" + command.operationKey()
                                + "' was already bound with a different request fingerprint");
            }
            try {
                Optional<StoredRun> storedRun =
                        runStore.findRun(RunKey.of(command.sessionKey(), bound.runId()));
                Optional<SessionSnapshot> header = sessionStore.find(command.sessionKey());
                if (storedRun.isPresent() && header.isPresent()) {
                    StoredRun found = storedRun.get();
                    RunCheckpoint checkpoint =
                            runStore.findCheckpoint(found.key()).orElse(null);
                    ExecutionFence storedFence = found.fence();
                    // Distinguish this exact start attempt's newly committed, undispatched run
                    // (matched by unique generated runId plus authoritative unexpired fence) from
                    // a prior idempotent operation owned or completed by another worker.
                    boolean ownedByThisAttempt = found.runId().equals(command.run().runId())
                            && found.state() == RunState.ACCEPTED
                            && storedFence != null
                            && storedFence.matches(
                                    command.fence().ownerId(), command.fence().generation())
                            && !storedFence.isExpiredAt(clock.instant());
                    if (ownedByThisAttempt) {
                        LOGGER.debug(
                                "Recovered ambiguously acknowledged start for run {} owned by this attempt; proceeding to dispatch",
                                found.runId());
                        List<JournalEvent> appendedEvents = List.of();
                        long watermark = 0L;
                        if (runStore instanceof RunEventJournal journal) {
                            appendedEvents = journal.readAfter(found.key(), 0L, 10);
                            watermark = journal.highWatermark(found.key());
                        }
                        return new CommitResult(
                                header.get(), found, checkpoint, watermark, appendedEvents, false);
                    }
                    return new CommitResult(
                            header.get(), found, checkpoint, 0L, List.of(), true);
                }
            } catch (RuntimeException reloadError) {
                JaException unknown = JaException.runAdmissionOutcomeUnknown(
                        "Run start transaction outcome is unknown for operationKey '"
                                + command.operationKey() + "'; reconcile before retrying",
                        error);
                unknown.addSuppressed(reloadError);
                throw unknown;
            }
        }
        throw JaException.runAdmissionOutcomeUnknown(
                "Run start transaction outcome is unknown for operationKey '"
                        + command.operationKey() + "'; reconcile before retrying",
                error);
    }

    /**
     * Identifies deterministic domain/conflict errors that are guaranteed not to represent an
     * ambiguous committed startup transaction.
     */
    private static boolean isDefinitivePreCommitFailure(RuntimeException error) {
        if (error instanceof SessionConflictException) {
            return true;
        }
        if (error instanceof JaException ja) {
            return switch (ja.errorCode()) {
                case INVALID_ARGUMENT,
                        EXECUTION_REJECTED,
                        SUSPENSION_CONFLICT,
                        SUSPENSION_EXPIRED,
                        RUN_OUTCOME_UNKNOWN,
                        CANCELLED,
                        INVALID_ATTACHMENT,
                        ATTACHMENT_TOO_LARGE,
                        UNSUPPORTED_MEDIA -> true;
                default -> false;
            };
        }
        return error instanceof IllegalArgumentException || error instanceof NullPointerException;
    }

    /** Sanitizes throwable diagnostics before logging or persisting. */
    private static String safeMessage(Throwable error) {
        String raw = error.getMessage() == null || error.getMessage().isBlank()
                ? error.getClass().getSimpleName()
                : error.getMessage();
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }
}
