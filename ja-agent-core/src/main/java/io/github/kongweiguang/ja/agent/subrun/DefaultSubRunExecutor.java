/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.subrun;


import io.github.kongweiguang.ja.agent.context.ContextProjection;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.profile.AccessScope;
import io.github.kongweiguang.ja.agent.profile.ProfileCeiling;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentResolver;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.OperationKeys;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.store.SessionStore;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
import io.github.kongweiguang.ja.agent.suspension.ChildOutcomeSummary;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonArray;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.MediaModality;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default sub-run coordinator enforcing monotonic permission narrowing, atomic durable admission,
 * linked cancellation propagation, and bounded waiting without depending on {@code AgentRuntime}.
 *
 * <p>Runtime-specific profile resolution, child execution dispatch, live lookup, and cancellation
 * are injected through {@link SubRunRuntimeAdapter} to eliminate circular construction graphs.
 *
 * @author kongweiguang
 */
public final class DefaultSubRunExecutor implements SubRunExecutor {
    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultSubRunExecutor.class);
    private static final int MAX_TITLE_LENGTH = 80;
    private static final int MAX_ERROR_LENGTH = 1_024;
    private static final Duration DEFAULT_WAIT_TIMEOUT = Duration.ofSeconds(30);
    private static final long POLL_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(50L);

    private final RunExecutionStore runStore;
    private final SessionStore sessionStore;
    private final SubRunRuntimeAdapter adapter;
    private final Clock clock;
    private final String ownerId;
    private final Duration leaseDuration;
    private final ConcurrentHashMap<RunKey, ActiveChild> activeChildren = new ConcurrentHashMap<>();

    /**
     * Creates a sub-run executor backed by durable store ports and a narrow runtime adapter.
     *
     * @param runStore durable run execution, child-listing, and atomic child-admission store
     * @param sessionStore durable session read-view and attachment store
     * @param adapter narrow runtime port decoupling child dispatch from {@code AgentRuntime}
     * @param clock authoritative UTC clock for timestamps and lease expiration
     * @param ownerId runtime instance identifier placed in initial child execution fences
     * @param leaseDuration initial execution lease duration assigned to admitted children
     */
    public DefaultSubRunExecutor(
            RunExecutionStore runStore,
            SessionStore sessionStore,
            SubRunRuntimeAdapter adapter,
            Clock clock,
            String ownerId,
            Duration leaseDuration) {
        this.runStore = Objects.requireNonNull(runStore, "runStore");
        this.sessionStore = Objects.requireNonNull(sessionStore, "sessionStore");
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (ownerId == null || ownerId.isBlank()) {
            throw JaException.invalidArgument("ownerId cannot be blank");
        }
        this.ownerId = ownerId;
        this.leaseDuration = Objects.requireNonNull(leaseDuration, "leaseDuration");
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw JaException.invalidArgument("leaseDuration must be positive");
        }
    }

    /**
     * Narrow adapter decoupling {@link DefaultSubRunExecutor} from {@code AgentRuntime}.
     *
     * @author kongweiguang
     */
    public interface SubRunRuntimeAdapter {
        /**
         * Resolves a child profile in the parent's tenant/user/session scope.
         *
         * <p>The scoped overload is authoritative for dynamic registries. The legacy id-only
         * overload remains as a compatibility adapter for existing embedders.
         *
         * @param sessionKey parent scope used for tenant-first resolution
         * @param profileId non-blank profile identifier
         * @return registered profile when available
         */
        default Optional<RunProfile> resolveProfile(SessionKey sessionKey, String profileId) {
            Objects.requireNonNull(sessionKey, "sessionKey");
            return resolveProfile(profileId);
        }

        /** Legacy id-only profile lookup retained for source compatibility. */
        default Optional<RunProfile> resolveProfile(String profileId) {
            return Optional.empty();
        }

        /** Returns the runtime-wide ceiling applied to the narrowed child snapshot. */
        default ProfileCeiling profileCeiling() {
            return ProfileCeiling.unrestricted();
        }

        /** Resolves a pinned parent definition when upgrading a legacy inherited snapshot to v3. */
        default Optional<RunProfile> resolveProfileForRecovery(
                SessionKey sessionKey,
                String profileId,
                String version,
                String expectedFingerprint) {
            Objects.requireNonNull(sessionKey, "sessionKey");
            return resolveProfile(sessionKey, profileId)
                    .filter(profile -> version.equals(profile.version())
                            && RunFingerprints.matches(profile, expectedFingerprint));
        }

        /**
         * Starts execution of an already-admitted child run under its frozen effective profile.
         *
         * @param admission committed durable child admission aggregate
         * @param taskMessage composed initial task message persisted for the child
         * @param effectiveProfile effective child profile with narrowed permissions
         * @param output optional structured output contract requested for the child
         * @param childCancellation cooperative cancellation source linked to the parent run
         * @param <T> decoded terminal output type
         * @return completion stage yielding the child run's terminal outcome
         */
        <T> CompletionStage<ChildRunResult<T>> startChildSessionRun(
                ChildRunAdmission admission,
                UserMessage taskMessage,
                RunProfileSnapshot effectiveProfile,
                OutputContract<T> output,
                CancellationTokenSource childCancellation);

        /**
         * Reattaches to an existing child after an idempotent retry, resuming it when necessary.
         * Legacy adapters may reject this optional operation rather than risking a duplicate run.
         */
        default <T> CompletionStage<ChildRunResult<T>> resumeChildSessionRun(
                RunKey childRun,
                OutputContract<T> output,
                CancellationTokenSource childCancellation) {
            throw JaException.runAdmissionOutcomeUnknown(
                    "Child run '" + childRun.runId()
                            + "' already exists and this runtime adapter cannot reattach to it",
                    null);
        }

        /**
         * Reads the current durable or live snapshot of a run by full tenant-scoped key.
         *
         * @param runKey tenant-scoped run identity
         * @return run record when present
         */
        Optional<StoredRun> findRun(RunKey runKey);

        /**
         * Reconstructs a typed terminal {@link AgentResult} from durable state using the caller's
         * output contract so peer-completed or acknowledgment-loss children restore real DTO values.
         *
         * @param stored confirmed terminal durable run record
         * @param output optional structured output contract requested for the child
         * @param <T> decoded terminal output type
         * @return resolved typed terminal result
         */
        <T> AgentResult<T> resolveTerminalRun(StoredRun stored, OutputContract<T> output);

        /**
         * Returns the parent run's live cooperative cancellation token for long-lived async child
         * runs, or {@link CancellationToken#none()} when no active parent handle is loaded.
         *
         * @param parentRun tenant-scoped parent run identity
         * @return live cooperative cancellation token bound to the parent run
         */
        default CancellationToken parentRunCancellation(RunKey parentRun) {
            return CancellationToken.none();
        }

        /**
         * Computes the authoritative fingerprint for a registered {@link RunProfile} matching
         * admission and recovery validation checks.
         *
         * @param profile registered target profile
         * @return deterministic SHA-256 fingerprint string
         */
        default String profileFingerprint(RunProfile profile) {
            return computeRegisteredProfileFingerprint(profile);
        }

        /**
         * Notifies the runtime after a child run reaches a terminal state so {@code SubRunEnded}
         * events and durable {@code CHILD_WAIT} suspensions can be driven cleanly.
         *
         * @param parentRun tenant-scoped parent run identity
         * @param childRun tenant-scoped child run identity
         * @param terminalState terminal lifecycle state reached by the child
         * @param errorCode safe error code when the child failed or cancelled, or {@code null}
         */
        default void onChildRunEnded(
                RunKey parentRun, RunKey childRun, RunState terminalState, String errorCode) {
            // Optional hook implemented by AgentRuntime.
        }

        /**
         * Requests cooperative cancellation of a run with a safe diagnostic reason.
         *
         * @param runKey tenant-scoped run identity to cancel
         * @param reason non-blank diagnostic reason
         */
        void abortRun(RunKey runKey, String reason);

        /**
         * Nudges only a locally resident run handle's cancellation token without issuing a second
         * durable {@code requestCancel} store write.
         */
        default void cancelLocalRun(RunKey runKey, String reason) {
            // Optional hook implemented by AgentRuntime.
        }

        /**
         * Returns {@code true} when cancellation of {@code parentRun} originates from graceful
         * runtime shutdown rather than a durable user-initiated business cancellation.
         *
         * @param parentRun tenant-scoped parent run identity
         * @return {@code true} when runtime or session shutdown requested cancellation
         */
        default boolean isShutdownCancellation(RunKey parentRun) {
            return false;
        }

        /**
         * Acquires the runtime's graceful-drain admission barrier before policy checks, durable
         * child admission, or dispatch handoff begin.
         *
         * @return idempotent closeable releasing the admission barrier when {@code spawn} exits
         */
        default AutoCloseable beginChildAdmission() {
            return () -> {
                // Optional barrier implemented by AgentRuntime.
            };
        }

        /**
         * Returns {@code true} while the runtime accepts new child runs (not draining or closing).
         *
         * @return {@code true} when new child admissions are permitted
         */
        default boolean acceptsNewWork() {
            return true;
        }

        /**
         * Returns {@code true} when forced runtime shutdown ({@code CLOSING}/{@code CLOSED}) has
         * begun, distinguishing it from graceful {@code DRAINING} where already-admitted child runs
         * must finish handoff cleanly.
         *
         * @return {@code true} when forced shutdown prevents completing admitted child handoff
         */
        default boolean isRuntimeClosing() {
            return !acceptsNewWork();
        }

        /**
         * Interrupts local child execution for graceful runtime shutdown by marking shutdown intent
         * before cancelling the handle token, preserving recoverable durable state.
         *
         * @param runKey tenant-scoped child run identity
         * @param reason diagnostic shutdown reason
         */
        default void interruptLocalForShutdown(RunKey runKey, String reason) {
            cancelLocalRun(runKey, reason);
        }
    }

    @Override
    public <T> ChildRunHandle<T> spawn(
            RunKey parentRun,
            RunProfileSnapshot parentProfile,
            int parentDepth,
            ChildRunRequest<T> request,
            CancellationToken parentCancellation) {
        Objects.requireNonNull(parentRun, "parentRun");
        Objects.requireNonNull(parentProfile, "parentProfile");
        if (parentDepth < 0) {
            throw JaException.invalidArgument("parentDepth cannot be negative");
        }
        Objects.requireNonNull(request, "request");
        if (!parentRun.sessionKey().equals(parentProfile.sessionKey())) {
            throw JaException.invalidArgument(
                    "parentProfile sessionKey must match parentRun sessionKey");
        }
        CancellationToken effectiveParentCancel =
                parentCancellation == null ? CancellationToken.none() : parentCancellation;
        if (effectiveParentCancel.isCancelled()) {
            throw JaException.cancelled(cancelMessage(effectiveParentCancel.reason()));
        }

        AutoCloseable admissionBarrier = Objects.requireNonNull(
                adapter.beginChildAdmission(), "beginChildAdmission returned null");
        try {
            if (!adapter.acceptsNewWork()) {
                throw JaException.executionRejected(
                        "Agent runtime is not accepting new child runs (draining or closing)");
            }
            return spawnWithAdmission(
                    parentRun, parentProfile, parentDepth, request, effectiveParentCancel);
        } finally {
            closeRegistration(admissionBarrier);
        }
    }

    /** Executes validated child admission and dispatch handoff while holding the drain barrier. */
    /** Persists child output policy in the checkpoint because recovery cannot infer it from schema identity. */
    private <T> ChildRunHandle<T> spawnWithAdmission(
            RunKey parentRun,
            RunProfileSnapshot parentProfile,
            int parentDepth,
            ChildRunRequest<T> request,
            CancellationToken effectiveParentCancel) {
        // Verify parent state (including durable cancellation intent on RUNNING parents)
        // before allocating child storage or freezing context.
        Instant now = clock.instant();
        Optional<StoredRun> storedParent = lookupRun(parentRun);
        if (storedParent.isPresent()) {
            RunTransitionRules.verifyParentForChildAdmission(storedParent.get(), now);
        }

        SubRunPolicy policy = parentProfile.subRunPolicy();
        int childDepth = Math.addExact(parentDepth, 1);
        // Replay is checked before capacity admission: retrying an existing active child must not
        // be rejected merely because that child still consumes its own concurrency slot.
        Optional<ChildRunHandle<T>> replay = findIdempotentReplay(parentRun, request);
        if (replay.isPresent()) {
            return replay.get();
        }
        int activeCount = countDurableActiveChildren(parentRun);
        // Local check provides an early diagnostic; runStore.admitChildRun remains the atomic authority.
        policy.validateSpawn(childDepth, activeCount);

        SessionKey parentKey = parentRun.sessionKey();
        RunProfile childProfile = resolveTargetProfile(parentKey, request.profileId());
        SessionKey childKey = childKey(parentRun, request);
        RunProfileSnapshot effectiveProfile = buildEffectiveProfile(
                parentProfile, childProfile, policy, childKey, request.output(), adapter);

        InitialContextSeed seed = buildContextSeed(
                parentRun, childDepth, request, policy.inheritAttachments(), now);
        UserMessage taskMessage = composeTaskMessage(request);
        String childRunId = UUID.randomUUID().toString();
        RunKey childRunKey = RunKey.of(childKey, childRunId);
        ExecutionFence fence = new ExecutionFence(ownerId, 0L, now.plus(leaseDuration));

        // Centralize effective output contract selection so (id == null) == (fingerprint == null).
        String outputContractId = request.output() != null ? request.output().id() : null;
        String outputContractFingerprint = request.output() != null
                ? request.output().fingerprint()
                : null;
        OutputProgress outputProgress = outputContractId == null
                ? OutputProgress.none()
                : new OutputProgress(
                        outputContractId,
                        outputContractFingerprint,
                        0,
                        null,
                        request.output().maxCorrectionAttempts());

        StoredRun initialRun = new StoredRun(
                childRunKey,
                RunState.ACCEPTED,
                ExecutionPhase.PREPARE_TURN,
                0L,
                fence,
                null,
                null,
                effectiveProfile,
                RunAccounting.ZERO,
                outputContractId,
                outputContractFingerprint,
                parentKey.sessionId(),
                parentRun.runId(),
                childDepth,
                null,
                null,
                null,
                now,
                now,
                null);
        Map<String, String> childMetadata = Map.of(
                "parentSessionId", parentKey.sessionId(),
                "parentRunId", parentRun.runId(),
                "profileId", effectiveProfile.profileId());
        // Caller identity is stable across profile hot-updates; legacy replay verifies the old
        // effective-snapshot fingerprint separately during reconciliation.
        String requestFingerprint = RunFingerprints.callerChild(parentRun, request);
        List<JournalEventDraft> events = List.of(new JournalEventDraft(
                "subrun.admitted",
                null,
                JsonObject.builder()
                        .put("parentSessionId", parentKey.sessionId())
                        .put("parentRunId", parentRun.runId())
                        .put("childSessionId", childKey.sessionId())
                        .put("childRunId", childRunId)
                        .put("profileId", effectiveProfile.profileId())
                        .put("depth", (long) childDepth)
                        .build()));

        String operationKey = request.operationKey() == null
                ? "ja-subrun:" + childRunId
                : OperationKeys.requireValidOperationKey(request.operationKey());
        ChildRunAdmission admission = ChildRunAdmission.prepare(
                parentRun,
                policy.maxConcurrentChildren(),
                childKey,
                childTitle(request.task()),
                childMetadata,
                seed,
                List.of(),
                List.of(taskMessage),
                initialRun,
                tipEntryId -> new RunCheckpoint(
                        childRunKey,
                        0L,
                        ExecutionPhase.PREPARE_TURN,
                        0,
                        tipEntryId,
                        null,
                        null,
                        effectiveProfile,
                        TurnSnapshot.initial(0),
                        RunAccounting.ZERO,
                        outputProgress,
                        PendingQueues.empty()),
                operationKey,
                requestFingerprint,
                fence,
                events,
                now,
                ChildRunAdmission::decodeBase64);

        ChildAdmissionOutcome admissionOutcome = admitChildRunDurably(
                admission, parentRun, childRunKey, operationKey, requestFingerprint, fence, request);
        if (admissionOutcome instanceof ChildAdmissionOutcome.CapacityRejected) {
            throw JaException.invalidArgument(
                    "Active child runs reached maxConcurrentChildren "
                            + policy.maxConcurrentChildren());
        }
        if (admissionOutcome instanceof ChildAdmissionOutcome.AlreadyTerminal terminal) {
            ChildRunResult<T> resolved = resolveTerminalChildResult(terminal.run(), request.output());
            safeNotifyChildEnded(parentRun, resolved);
            return new ChildRunHandle<>(
                    terminal.run().key(),
                    CompletableFuture.completedFuture(resolved),
                    () -> {
                        // Child run is already terminal; cooperative abort is a no-op.
                    });
        }
        if (admissionOutcome instanceof ChildAdmissionOutcome.Replayed) {
            // Another caller won the atomic child-admission race. Reattach to its durable run;
            // never dispatch the losing, non-persisted run id from this admission attempt.
            return findIdempotentReplay(parentRun, request)
                    .orElseThrow(() -> JaException.runAdmissionOutcomeUnknown(
                            "Child admission replayed but its durable operation could not be reloaded",
                            null));
        }

        CancellationToken liveParentCancel = Optional.ofNullable(
                        adapter.parentRunCancellation(parentRun))
                .orElse(CancellationToken.none());
        CancellationTokenSource childCancellation = new CancellationTokenSource();
        AtomicBoolean cancelForwarded = new AtomicBoolean();
        AutoCloseable explicitCancelReg = null;
        AutoCloseable liveCancelReg = null;
        try {
            // Propagate both explicit parentCancellation (for custom adapters honoring the
            // SubRunExecutor contract) and adapter.parentRunCancellation (for DelegateSubtaskTool,
            // which passes CancellationToken.none() after tool admission).
            if (effectiveParentCancel != CancellationToken.none()) {
                explicitCancelReg = effectiveParentCancel.onCancel(() -> {
                    if (cancelForwarded.compareAndSet(false, true)) {
                        String reason = cancelMessage(effectiveParentCancel.reason());
                        forwardParentCancellation(parentRun, childRunKey, childCancellation, reason);
                    }
                });
            }
            if (liveParentCancel != CancellationToken.none()
                    && liveParentCancel != effectiveParentCancel) {
                liveCancelReg = liveParentCancel.onCancel(() -> {
                    if (cancelForwarded.compareAndSet(false, true)) {
                        String reason = cancelMessage(liveParentCancel.reason());
                        forwardParentCancellation(parentRun, childRunKey, childCancellation, reason);
                    }
                });
            }
        } catch (RuntimeException error) {
            closeRegistration(liveCancelReg);
            closeRegistration(explicitCancelReg);
            closeCancellation(childCancellation);
            throw error;
        }
        // Guard the narrow window where either parent cancellation source fired during admission.
        CancellationToken triggered = effectiveParentCancel.isCancelled()
                ? effectiveParentCancel
                : (liveParentCancel.isCancelled() ? liveParentCancel : null);
        if (triggered != null) {
            closeRegistration(liveCancelReg);
            closeRegistration(explicitCancelReg);
            closeCancellation(childCancellation);
            String reason = cancelMessage(triggered.reason());
            if (adapter.isShutdownCancellation(parentRun) || adapter.isRuntimeClosing()) {
                if (cancelForwarded.compareAndSet(false, true)) {
                    adapter.interruptLocalForShutdown(childRunKey, reason);
                }
                throw JaException.runAdmissionOutcomeUnknown(
                        "Child run '" + childRunKey.runId()
                                + "' was durably admitted before forced shutdown; reconcile or recover before retrying",
                        null);
            }
            CancelResult cancelResult = null;
            if (cancelForwarded.compareAndSet(false, true)) {
                cancelResult = safeRequestCancel(
                        parentRun,
                        childRunKey,
                        "subrun-parent-cancel:" + childRunKey.runId(),
                        reason);
                safeAbortRun(childRunKey, reason);
                adapter.cancelLocalRun(childRunKey, reason);
            }
            if (isConfirmedTerminalCancelled(childRunKey, cancelResult)) {
                throw JaException.cancelled(reason);
            }
            throw JaException.runAdmissionOutcomeUnknown(
                    "Child run '" + childRunKey.runId()
                            + "' was admitted and cancellation is pending or unconfirmed; reconcile before retrying",
                    null);
        }
        if (adapter.isRuntimeClosing() || adapter.isShutdownCancellation(parentRun)) {
            closeRegistration(liveCancelReg);
            closeRegistration(explicitCancelReg);
            closeCancellation(childCancellation);
            adapter.interruptLocalForShutdown(
                    childRunKey, "Runtime shutting down before child dispatch");
            throw JaException.runAdmissionOutcomeUnknown(
                    "Child run '" + childRunKey.runId()
                            + "' was durably admitted before forced shutdown; reconcile or recover before retrying",
                    null);
        }

        ActiveChild active = new ActiveChild(
                parentRun, childCancellation, explicitCancelReg, liveCancelReg);
        activeChildren.put(childRunKey, active);

        CompletionStage<ChildRunResult<T>> rawStage;
        try {
            rawStage = Objects.requireNonNull(
                    adapter.startChildSessionRun(
                            admission,
                            taskMessage,
                            effectiveProfile,
                            request.output(),
                            childCancellation),
                    "startChildSessionRun returned null");
        } catch (RuntimeException error) {
            cleanupChild(childRunKey, active);
            if (error instanceof JaException ja
                    && ja.errorCode() == JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN) {
                adapter.interruptLocalForShutdown(
                        childRunKey, "Child session shut down before child dispatch");
                throw ja;
            }
            if (adapter.isShutdownCancellation(parentRun) || adapter.isRuntimeClosing()) {
                adapter.interruptLocalForShutdown(
                        childRunKey, "Runtime shutting down before child dispatch");
                throw JaException.runAdmissionOutcomeUnknown(
                        "Child run '" + childRunKey.runId()
                                + "' was durably admitted before forced shutdown; reconcile or recover before retrying",
                        error);
            }
            safeAbortRun(childRunKey, "Failed to start child run");
            verifyOrCancelFailedChildStart(parentRun, childRunKey, childRunId, error);
            throw error;
        }

        CompletableFuture<ChildRunResult<T>> managedStage = new CompletableFuture<>();
        rawStage.whenComplete((result, error) -> {
            try {
                if (error != null) {
                    handleChildStageFailure(
                            parentRun, childRunKey, active, request.output(), error, managedStage);
                    return;
                }
                if (result == null
                        || result.terminalState() == null
                        || !result.terminalState().isTerminal()) {
                    cleanupChild(childRunKey, active);
                    managedStage.completeExceptionally(JaException.runAdmissionOutcomeUnknown(
                            "Child run '" + childRunKey.runId()
                                    + "' ended without a confirmed terminal state",
                            null));
                    return;
                }
                cleanupChild(childRunKey, active);
                safeNotifyChildEnded(parentRun, result);
                managedStage.complete(result);
            } catch (Throwable unexpected) {
                cleanupChild(childRunKey, active);
                managedStage.completeExceptionally(unexpected);
            }
        });

        Runnable abortAction = () -> {
            String reason = "Child run cancelled by parent run";
            childCancellation.cancel(reason);
            try {
                runStore.requestCancel(new CancelRequest(
                        childRunKey,
                        "subrun-handle:" + childRunId,
                        "subrun:" + parentRun.runId(),
                        reason));
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed durable cancel request for child run {}: {}",
                        childRunKey.runId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            }
            adapter.cancelLocalRun(childRunKey, reason);
        };
        return new ChildRunHandle<>(childRunKey, managedStage, abortAction);
    }

    @Override
    public ChildWaitResult waitForChildren(
            RunKey parentRun,
            List<RunKey> childRuns,
            boolean requireAll,
            Duration timeout,
            CancellationToken cancellation) {
        Objects.requireNonNull(parentRun, "parentRun");
        Objects.requireNonNull(childRuns, "childRuns");
        if (childRuns.isEmpty()) {
            throw JaException.invalidArgument("childRuns cannot be empty");
        }
        Duration effectiveTimeout = timeout == null ? DEFAULT_WAIT_TIMEOUT : timeout;
        if (effectiveTimeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        CancellationToken effectiveCancel =
                cancellation == null ? CancellationToken.none() : cancellation;

        List<RunKey> uniqueChildren = deduplicateAndValidateOwnership(parentRun, childRuns);
        long timeoutNanos = safeToNanos(effectiveTimeout);
        long deadlineNanos = System.nanoTime() + timeoutNanos;

        while (true) {
            effectiveCancel.throwIfCancelled();
            List<ChildOutcomeSummary> outcomes = new ArrayList<>(uniqueChildren.size());
            int terminalCount = 0;
            for (RunKey childKey : uniqueChildren) {
                StoredRun stored = findOwnedChild(parentRun, childKey)
                        .orElseThrow(() -> JaException.invalidArgument(
                                "Child run not found for parent run: " + childKey.runId()));
                if (stored.state().isTerminal()) {
                    terminalCount++;
                }
                outcomes.add(toOutcomeSummary(stored));
            }
            boolean satisfied = requireAll
                    ? terminalCount == uniqueChildren.size()
                    : terminalCount > 0;
            if (satisfied) {
                return new ChildWaitResult(outcomes, false);
            }
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                return new ChildWaitResult(outcomes, true);
            }
            awaitNextChange(uniqueChildren, Math.min(remainingNanos, POLL_INTERVAL_NANOS), effectiveCancel);
        }
    }

    @Override
    public CancelResult cancelChild(RunKey parent, CancelRequest request) {
        Objects.requireNonNull(parent, "parent");
        Objects.requireNonNull(request, "request");
        RunKey childRun = request.runKey();
        findOwnedChild(parent, childRun)
                .orElseThrow(() -> JaException.invalidArgument(
                        "Child run not found for parent run: " + childRun.runId()));
        String normalizedReason = SensitiveDataSanitizer.sanitizeDiagnostic(
                request.reason(), MAX_ERROR_LENGTH);
        CancelRequest sanitized = new CancelRequest(
                childRun, request.operationKey(), request.actor(), normalizedReason);
        CancelResult result = runStore.requestCancel(sanitized);
        ActiveChild active = activeChildren.get(childRun);
        if (active != null && active.parentRun.equals(parent)) {
            active.childCancellation.cancel(normalizedReason);
        }
        adapter.cancelLocalRun(childRun, normalizedReason);
        return result;
    }

    @Override
    public Optional<ChildRunResult<?>> getChildResult(RunKey parentRun, RunKey childRun) {
        Objects.requireNonNull(parentRun, "parentRun");
        Objects.requireNonNull(childRun, "childRun");
        return findOwnedChild(parentRun, childRun).map(this::toChildRunResult);
    }

    /**
     * Resolves an optional explicit profile id through the runtime adapter.
     */
    private RunProfile resolveTargetProfile(SessionKey parentKey, String profileId) {
        if (profileId == null) {
            return null;
        }
        return adapter.resolveProfile(parentKey, profileId)
                .orElseThrow(() -> JaException.invalidArgument(
                        "Unknown sub-run profile: " + profileId));
    }

    /** Uses a deterministic child partition only when the caller supplied an idempotency key. */
    private static SessionKey childKey(RunKey parentRun, ChildRunRequest<?> request) {
        SessionKey parentKey = parentRun.sessionKey();
        if (request.operationKey() == null) {
            return new SessionKey(
                    parentKey.tenantId(), parentKey.userId(), "sub-" + UUID.randomUUID());
        }
        String operationKey = OperationKeys.requireValidOperationKey(request.operationKey());
        String material = parentKey.tenantId() + "\\n" + parentKey.userId() + "\\n"
                + parentKey.sessionId() + "\\n" + parentRun.runId() + "\\n" + operationKey;
        return new SessionKey(
                parentKey.tenantId(),
                parentKey.userId(),
                "sub-" + UUID.nameUUIDFromBytes(
                        material.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /** Returns the original child for a compatible retry, or empty for a first-time operation. */
    private <T> Optional<ChildRunHandle<T>> findIdempotentReplay(
            RunKey parentRun, ChildRunRequest<T> request) {
        if (request.operationKey() == null) {
            return Optional.empty();
        }
        Optional<ChildOperationBinding> binding = findChildOperation(parentRun, request);
        if (binding.isEmpty()) {
            return Optional.empty();
        }
        StoredOperation existingOp = binding.get().operation();
        StoredRun existingRun = binding.get().run();
        RunKey existingKey = existingRun.key();
        SessionKey childKey = existingKey.sessionKey();
        String operationKey = existingOp.operationKey();
        if (!parentRun.sessionId().equals(existingRun.parentSessionId())
                || !parentRun.runId().equals(existingRun.parentRunId())) {
            throw new SessionConflictException(
                    childKey.sessionId(),
                    "Child operation key '" + operationKey
                            + "' is bound to a different parent run");
        }
        String callerFingerprint = RunFingerprints.callerChild(parentRun, request);
        if (!matchesChildRequest(
                parentRun, request, callerFingerprint, existingOp, existingRun)) {
            throw new SessionConflictException(
                    childKey.sessionId(),
                    "Operation key '" + operationKey
                            + "' was already bound with a different request fingerprint");
        }

        CancellationTokenSource childCancellation = new CancellationTokenSource();
        CompletionStage<ChildRunResult<T>> stage;
        if (existingRun.state().isTerminal()) {
            stage = CompletableFuture.completedFuture(
                    resolveTerminalChildResult(existingRun, request.output()));
        } else {
            stage = Objects.requireNonNull(
                    adapter.resumeChildSessionRun(
                            existingKey, request.output(), childCancellation),
                    "resumeChildSessionRun returned null");
        }
        Runnable abortAction = () -> {
            if (existingRun.state().isTerminal()) {
                return;
            }
            String reason = "Child run cancelled by idempotent retry handle";
            childCancellation.cancel(reason);
            try {
                // Durable cancellation is required even when a restarted runtime has no cached
                // child facade; a local-only adapter callback would otherwise silently do nothing.
                runStore.requestCancel(new CancelRequest(
                        existingKey,
                        "subrun-handle:" + existingKey.runId(),
                        "subrun:" + parentRun.runId(),
                        reason));
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed durable cancel request for replayed child run {}: {}",
                        existingKey.runId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            }
            adapter.cancelLocalRun(existingKey, reason);
        };
        return Optional.of(new ChildRunHandle<>(existingKey, stage, abortAction));
    }

    /** Finds both deterministic new bindings and legacy random-partition child bindings. */
    private Optional<ChildOperationBinding> findChildOperation(
            RunKey parentRun, ChildRunRequest<?> request) {
        String operationKey = OperationKeys.requireValidOperationKey(request.operationKey());
        SessionKey deterministicKey = childKey(parentRun, request);
        Optional<StoredOperation> direct = runStore.findOperation(deterministicKey, operationKey);
        if (direct.isPresent()) {
            return Optional.of(loadChildOperation(deterministicKey, direct.get()));
        }
        List<StoredRun> children = runStore.findChildren(parentRun);
        if (children != null) {
            for (StoredRun child : children) {
                Optional<StoredOperation> legacy = runStore.findOperation(
                        child.sessionKey(), operationKey);
                if (legacy.isPresent() && child.runId().equals(legacy.get().runId())) {
                    return Optional.of(new ChildOperationBinding(legacy.get(), child));
                }
            }
        }
        return Optional.empty();
    }

    /** Loads the run referenced by an operation, failing closed if the binding is dangling. */
    private ChildOperationBinding loadChildOperation(
            SessionKey childKey, StoredOperation operation) {
        RunKey runKey = RunKey.of(childKey, operation.runId());
        StoredRun run = runStore.findRun(runKey)
                .orElseThrow(() -> JaException.runAdmissionOutcomeUnknown(
                        "Child operation key '" + operation.operationKey()
                                + "' is bound to missing run '" + runKey.runId() + "'",
                        null));
        return new ChildOperationBinding(operation, run);
    }

    /** Durable operation and its referenced child run. */
    private record ChildOperationBinding(StoredOperation operation, StoredRun run) {
    }

    /** Checks caller-only identity first, then the legacy effective-snapshot fingerprint. */
    private static boolean matchesChildRequest(
            RunKey parentRun,
            ChildRunRequest<?> request,
            String requestFingerprint,
            StoredOperation existingOp,
            StoredRun existingRun) {
        if (requestFingerprint.equals(existingOp.requestFingerprint())) {
            return true;
        }
        return existingRun != null
                && existingOp.requestFingerprint().equals(
                        RunFingerprints.child(parentRun, existingRun.profile(), request));
    }

    /**
     * Evaluates a durable {@code CHILD_WAIT} item against current owned child states, returning a
     * {@link ChildWaitResult} only once the wait condition is satisfied.
     *
     * @param parentRun tenant-scoped parent run identity
     * @param request durable child-wait specification
     * @return satisfied wait result, or empty when more children must complete first
     */
    public Optional<ChildWaitResult> evaluateChildWait(
            RunKey parentRun, ChildWaitRequest request) {
        Objects.requireNonNull(parentRun, "parentRun");
        Objects.requireNonNull(request, "request");
        List<RunKey> uniqueChildren = deduplicateAndValidateOwnership(parentRun, request.childRuns());
        List<ChildOutcomeSummary> outcomes = new ArrayList<>(uniqueChildren.size());
        int terminalCount = 0;
        for (RunKey childKey : uniqueChildren) {
            Optional<StoredRun> found = findOwnedChild(parentRun, childKey);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            StoredRun stored = found.get();
            if (stored.state().isTerminal()) {
                terminalCount++;
            }
            outcomes.add(toOutcomeSummary(stored));
        }
        boolean satisfied = request.requireAll()
                ? terminalCount == uniqueChildren.size()
                : terminalCount > 0;
        return satisfied ? Optional.of(new ChildWaitResult(outcomes, false)) : Optional.empty();
    }

    /**
     * Evaluates an expired durable {@code CHILD_WAIT} item and returns {@code timedOut = true}
     * carrying every owned child outcome observed so far so completed children are never dropped.
     *
     * @param parentRun tenant-scoped parent run identity
     * @param request durable child-wait specification
     * @return timeout result preserving real partial child outcomes
     */
    public ChildWaitResult evaluateChildWaitForTimeout(
            RunKey parentRun, ChildWaitRequest request) {
        Objects.requireNonNull(parentRun, "parentRun");
        Objects.requireNonNull(request, "request");
        List<RunKey> uniqueChildren = deduplicateAndValidateOwnership(parentRun, request.childRuns());
        List<ChildOutcomeSummary> outcomes = new ArrayList<>(uniqueChildren.size());
        for (RunKey childKey : uniqueChildren) {
            findOwnedChild(parentRun, childKey)
                    .map(this::toOutcomeSummary)
                    .ifPresent(outcomes::add);
        }
        return new ChildWaitResult(outcomes, true);
    }

    /**
     * Builds a v3 child snapshot by intersecting every authorization layer, including explicit
     * deny-all scopes and the runtime ceiling. Empty legacy projections are never reinterpreted
     * as allow-all when an authoritative scope says {@link AccessScope#none()}.
     */
    private static RunProfileSnapshot buildEffectiveProfile(
            RunProfileSnapshot parentProfile,
            RunProfile childProfile,
            SubRunPolicy parentPolicy,
            SessionKey childKey,
            OutputContract<?> requestedOutput,
            SubRunRuntimeAdapter adapter) {
        ProfileCeiling ceiling = adapter.profileCeiling();
        AccessScope effectiveTools = parentProfile.toolScope()
                .intersect(childProfile == null ? AccessScope.all() : childProfile.toolScope())
                .intersect(AccessScope.fromLegacyAllowlist(parentPolicy.allowedTools()))
                .intersect(ceiling.toolScope());
        AccessScope effectiveMcp = parentProfile.mcpServerScope()
                .intersect(childProfile == null
                        ? AccessScope.all()
                        : childProfile.mcpServerScope())
                .intersect(ceiling.mcpServerScope());
        SubRunPolicy effectiveSubRunPolicy = childProfile == null
                ? narrowSubRunPolicy(parentPolicy, parentPolicy, effectiveTools)
                : narrowSubRunPolicy(parentPolicy, childProfile.subRunPolicy(), effectiveTools);

        String profileId = childProfile == null ? parentProfile.profileId() : childProfile.id();
        String version = childProfile == null ? parentProfile.version() : childProfile.version();
        ModelRef defaultModel = childProfile == null
                ? parentProfile.defaultModel()
                : childProfile.defaultModel();
        List<ModelRef> requestedCandidates = childProfile == null
                ? parentProfile.candidateModels()
                : childProfile.candidateModels();
        if (childProfile != null && !parentProfile.isModelAllowed(defaultModel)) {
            throw JaException.executionRejected(
                    "Child profile '" + childProfile.id()
                            + "' defaultModel is outside parent profile '"
                            + parentProfile.profileId() + "' candidateModels");
        }
        List<ModelRef> candidateModels = new ArrayList<>();
        for (ModelRef candidate : requestedCandidates) {
            if (parentProfile.isModelAllowed(candidate)
                    && ceiling.permitsModel(candidate)
                    && !candidateModels.contains(candidate)) {
                candidateModels.add(candidate);
            }
        }
        if (!ceiling.permitsModel(defaultModel) || !candidateModels.contains(defaultModel)) {
            throw JaException.executionRejected(
                    "Child profile '" + profileId
                            + "' has no authorized default model after parent and ceiling narrowing");
        }

        RunBudget budget = childProfile == null
                ? parentProfile.budget()
                : RunBudget.narrow(parentProfile.budget(), childProfile.defaultBudget());
        budget = RunBudget.narrow(ceiling.budget(), budget);
        ApprovalConstraints approvalConstraints = ApprovalConstraints.merge(
                parentProfile.approvalConstraints(),
                childProfile == null
                        ? ApprovalConstraints.none()
                        : childProfile.approvalConstraints());
        approvalConstraints = ApprovalConstraints.merge(
                approvalConstraints, ceiling.approvalConstraints());
        Integer maxTurns = minNullable(
                parentProfile.maxTurns(),
                childProfile == null ? null : childProfile.maxTurns());
        maxTurns = minNullable(maxTurns, ceiling.maxTurns());
        var contextPolicy = childProfile != null && childProfile.contextPolicy() != null
                ? childProfile.contextPolicy()
                : parentProfile.contextPolicy();
        var toolPolicy = childProfile == null
                ? parentProfile.toolExecutionPolicy()
                : childProfile.toolExecutionPolicy();
        var loopGuard = childProfile == null
                ? parentProfile.loopGuardPolicy()
                : childProfile.loopGuardPolicy();
        var cachePolicy = childProfile == null
                ? parentProfile.cachePolicy()
                : childProfile.cachePolicy();
        var thinking = childProfile == null
                ? parentProfile.thinkingLevel()
                : childProfile.thinkingLevel();
        String outputContractId = requestedOutput != null ? requestedOutput.id() : null;
        // Keep the registered definition fingerprint: recovery separately verifies that the
        // narrowed snapshot remains within that definition and the currently active scope. When
        // inheriting a legacy parent, upgrade its fingerprint only if the scoped resolver can
        // supply the pinned definition; otherwise fail closed rather than emitting an
        // unverifiable v3 fingerprint or silently downgrading the child to v2.
        String fingerprint = childProfile == null
                ? parentProfile.fingerprint()
                : adapter.profileFingerprint(childProfile);
        String fingerprintVersion = "v3";
        if (childProfile == null && !"v3".equals(parentProfile.fingerprintVersion())) {
            Optional<RunProfile> pinnedParent = adapter.resolveProfileForRecovery(
                    parentProfile.sessionKey(),
                    parentProfile.profileId(),
                    parentProfile.version(),
                    parentProfile.fingerprint());
            if (pinnedParent.isPresent()) {
                if (!RunFingerprints.matches(pinnedParent.get(), parentProfile)) {
                    throw JaException.executionRejected(
                            "Legacy parent snapshot does not preserve the pinned dynamic policy fields");
                }
                fingerprint = adapter.profileFingerprint(pinnedParent.get());
            } else {
                throw JaException.executionRejected(
                        "Pinned parent profile '" + parentProfile.profileId()
                                + "' version '" + parentProfile.version()
                                + "' is unavailable for a v3 child snapshot");
            }
        }

        return new RunProfileSnapshot(
                profileId,
                version,
                fingerprint,
                childKey,
                defaultModel,
                List.copyOf(candidateModels),
                projectScope(effectiveTools),
                projectScope(effectiveMcp),
                budget,
                toolPolicy,
                loopGuard,
                cachePolicy,
                thinking,
                effectiveSubRunPolicy,
                outputContractId,
                parentProfile.maxTokens(),
                parentProfile.temperature(),
                effectiveTools,
                effectiveMcp,
                contextPolicy,
                approvalConstraints,
                maxTurns,
                fingerprintVersion);
    }

    /** Projects an explicit scope without losing ALL versus NONE in the legacy collection. */
    private static Set<String> projectScope(AccessScope scope) {
        return scope.mode() == AccessScope.Mode.ONLY ? scope.allowedIds() : Set.of();
    }

    /** Returns the smallest non-null turn cap, preserving an entirely uncapped result as null. */
    private static Integer minNullable(Integer first, Integer second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return Math.min(first, second);
    }

    /** Narrows grandchild policy without allowing a deny-all scope to become inherit-all. */
    private static SubRunPolicy narrowSubRunPolicy(
            SubRunPolicy parentPolicy, SubRunPolicy childPolicy, AccessScope effectiveTools) {
        int maxDepth = Math.min(parentPolicy.maxDepth(), childPolicy.maxDepth());
        int maxConcurrent = Math.min(
                parentPolicy.maxConcurrentChildren(), childPolicy.maxConcurrentChildren());
        AccessScope narrowedTools = AccessScope.fromLegacyAllowlist(parentPolicy.allowedTools())
                .intersect(AccessScope.fromLegacyAllowlist(childPolicy.allowedTools()))
                .intersect(effectiveTools);
        if (maxDepth == 0 || maxConcurrent == 0 || narrowedTools.isNone()) {
            return SubRunPolicy.disabled();
        }
        boolean inheritAttachments =
                parentPolicy.inheritAttachments() && childPolicy.inheritAttachments();
        return new SubRunPolicy(
                maxDepth, maxConcurrent, inheritAttachments, projectScope(narrowedTools));
    }

    /**
     * Freezes parent context at spawn time using the store's active-path read view.
     */
    private InitialContextSeed buildContextSeed(
            RunKey parentRun,
            int childDepth,
            ChildRunRequest<?> request,
            boolean inheritAttachments,
            Instant now) {
        SessionKey parentKey = parentRun.sessionKey();
        if (!request.inheritContext()) {
            Optional<SessionSnapshot> header = sessionStore.find(parentKey);
            long version = header.map(SessionSnapshot::version).orElse(0L);
            String tipEntryId = header.map(SessionSnapshot::tipEntryId).orElse(null);
            return new InitialContextSeed(
                    parentKey,
                    parentRun.runId(),
                    version,
                    tipEntryId,
                    List.of(),
                    request.backgroundSummary(),
                    childDepth,
                    now);
        }
        SessionReadView readView = sessionStore.readActive(parentKey);
        AttachmentResolver resolver = inheritAttachments
                ? reference -> resolveParentAttachment(parentKey, reference)
                : null;
        List<Message> projected = projectReadView(readView, resolver, inheritAttachments);
        return new InitialContextSeed(
                parentKey,
                parentRun.runId(),
                readView.session().version(),
                readView.session().tipEntryId(),
                projected,
                request.backgroundSummary(),
                childDepth,
                now);
    }

    /**
     * Projects a single-transaction {@link SessionReadView} while excluding any trailing open tool
     * batch (typically the currently executing delegation call) and enforcing closed tool pairs.
     */
    private static List<Message> projectReadView(
            SessionReadView readView, AttachmentResolver resolver, boolean inheritAttachments) {
        List<SessionEntry> entries = readView.activeEntries();
        int endExclusive = trimTrailingOpenToolBatch(entries);
        List<Message> messages = new ArrayList<>();
        CompactionPayload boundary = readView.boundary();
        if (boundary != null) {
            messages.add(ContextProjection.formatSummaryMessage(
                    boundary.summary(), readView.session().updatedAt()));
        }
        for (int index = 0; index < endExclusive; index++) {
            SessionEntry entry = entries.get(index);
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            JsonValue payload = inheritAttachments ? entry.payload() : omitAttachments(entry.payload());
            messages.add(MessageCodec.fromJson(payload, inheritAttachments ? resolver : null));
        }
        return ContextProjection.closeToolPairs(messages);
    }

    /**
     * Finds the start of any trailing assistant tool-call batch lacking matching tool results so the
     * child never inherits an unclosed in-flight delegation call.
     */
    private static int trimTrailingOpenToolBatch(List<SessionEntry> path) {
        List<String> pending = new ArrayList<>();
        int pendingStart = -1;
        for (int index = 0; index < path.size(); index++) {
            SessionEntry entry = path.get(index);
            if (entry.type() != EntryType.MESSAGE || !(entry.payload() instanceof JsonObject payload)) {
                continue;
            }
            String type = optionalString(payload, "type");
            if ("tool-result".equals(type)) {
                String callId = optionalString(payload, "toolCallId");
                if (callId != null) {
                    int match = pending.indexOf(callId);
                    if (match >= 0) {
                        pending.remove(match);
                    }
                }
                continue;
            }
            if (!pending.isEmpty()) {
                pending.clear();
                pendingStart = -1;
            }
            if ("assistant".equals(type)) {
                List<String> callIds = extractToolCallIds(payload);
                if (!callIds.isEmpty()) {
                    pending.addAll(callIds);
                    pendingStart = index;
                }
            }
        }
        return !pending.isEmpty() && pendingStart >= 0 ? pendingStart : path.size();
    }

    /** Extracts tool call ids from persisted assistant JSON without decoding attachments. */
    private static List<String> extractToolCallIds(JsonObject payload) {
        JsonValue content = payload.get("content");
        if (!(content instanceof JsonArray array)) {
            return List.of();
        }
        List<String> ids = new ArrayList<>();
        for (JsonValue value : array.values()) {
            if (value instanceof JsonObject block && "tool-call".equals(optionalString(block, "type"))) {
                String id = optionalString(block, "id");
                if (id != null) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /** Replaces attachment blocks with safe text markers so omitted payloads are never loaded. */
    private static JsonValue omitAttachments(JsonValue payload) {
        if (!(payload instanceof JsonObject object)) {
            return payload;
        }
        JsonValue content = object.get("content");
        if (!(content instanceof JsonArray array)) {
            return object;
        }
        List<JsonValue> blocks = new ArrayList<>(array.size());
        for (JsonValue value : array.values()) {
            if (value instanceof JsonObject block) {
                String type = optionalString(block, "type");
                if ("attachment".equals(type) || "image".equals(type) || "document".equals(type)) {
                    String mime = optionalString(block, "mimeType");
                    String safeMime = mime == null || mime.isBlank() ? "unknown" : mime.strip();
                    blocks.add(JsonObject.builder()
                            .put("type", "text")
                            .put("text", "[omitted attachment: " + safeMime + "]")
                            .build());
                    continue;
                }
            }
            blocks.add(value);
        }
        JsonObject.Builder builder = JsonObject.builder();
        for (Map.Entry<String, JsonValue> field : object.fields().entrySet()) {
            if ("content".equals(field.getKey())) {
                builder.put("content", JsonArray.of(blocks));
            } else {
                builder.put(field.getKey(), field.getValue());
            }
        }
        return builder.build();
    }

    /** Rehydrates one parent attachment reference when attachment inheritance is explicitly enabled. */
    private AttachmentContent resolveParentAttachment(SessionKey parentKey, AttachmentRef reference) {
        StoredAttachment stored = sessionStore.findAttachment(parentKey, reference.attachmentId())
                .orElseThrow(() -> JaException.invalidAttachment(
                        "Attachment not found for parent session: " + reference.attachmentId()));
        String base64 = Base64.getEncoder().encodeToString(stored.content());
        if (reference.modality() == MediaModality.IMAGE) {
            return new ImageContent(base64, reference.mimeType());
        }
        String fileName = reference.fileName() == null || reference.fileName().isBlank()
                ? "attachment"
                : reference.fileName();
        return new DocumentContent(base64, reference.mimeType(), fileName);
    }

    /** Counts durable non-terminal children consuming admission slots under {@code parentRun}. */
    private int countDurableActiveChildren(RunKey parentRun) {
        int count = 0;
        for (StoredRun child : runStore.findChildren(parentRun)) {
            if (ChildRunAdmission.isAdmissionActive(child.state())) {
                count++;
            }
        }
        return count;
    }

    /** Deduplicates child keys and ensures each shares the parent tenant and user partitions. */
    private static List<RunKey> deduplicateAndValidateOwnership(RunKey parentRun, List<RunKey> childRuns) {
        LinkedHashSet<RunKey> unique = new LinkedHashSet<>();
        SessionKey parentKey = parentRun.sessionKey();
        for (RunKey childKey : childRuns) {
            Objects.requireNonNull(childKey, "childRuns element");
            if (!parentKey.tenantId().equals(childKey.tenantId())
                    || !parentKey.userId().equals(childKey.userId())) {
                throw JaException.invalidArgument(
                        "Child run does not belong to parent tenant/user partition: " + childKey.runId());
            }
            unique.add(childKey);
        }
        return List.copyOf(unique);
    }

    /** Looks up a child run and verifies exact parent session and run ownership. */
    private Optional<StoredRun> findOwnedChild(RunKey parentRun, RunKey childRun) {
        SessionKey parentKey = parentRun.sessionKey();
        SessionKey childKey = childRun.sessionKey();
        if (!parentKey.tenantId().equals(childKey.tenantId())
                || !parentKey.userId().equals(childKey.userId())) {
            return Optional.empty();
        }
        Optional<StoredRun> found = lookupRun(childRun);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        StoredRun stored = found.get();
        if (!parentKey.sessionId().equals(stored.parentSessionId())
                || !parentRun.runId().equals(stored.parentRunId())) {
            return Optional.empty();
        }
        return found;
    }

    /** Queries the runtime adapter first so live in-memory transitions are visible before falling back to store. */
    private Optional<StoredRun> lookupRun(RunKey runKey) {
        return adapter.findRun(runKey).or(() -> runStore.findRun(runKey));
    }

    /** Blocks briefly until a tracked child changes, cancellation fires, or the poll slice elapses. */
    private void awaitNextChange(List<RunKey> childRuns, long waitNanos, CancellationToken cancellation) {
        CompletableFuture<Void> signal = new CompletableFuture<>();
        List<AutoCloseable> registrations = new ArrayList<>();
        registrations.add(cancellation.onCancel(() -> signal.complete(null)));
        for (RunKey childKey : childRuns) {
            ActiveChild active = activeChildren.get(childKey);
            if (active != null) {
                registrations.add(active.onDone(() -> signal.complete(null)));
            }
        }
        try {
            signal.get(waitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException ignored) {
            // Expected poll boundary so durable-only children are re-checked cleanly.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw JaException.cancelled("Interrupted while waiting for child runs", interrupted);
        } catch (ExecutionException error) {
            throw JaException.internalError("Failed while waiting for child runs", error.getCause());
        } finally {
            for (AutoCloseable registration : registrations) {
                closeRegistration(registration);
            }
        }
    }

    /** Maps a durable run record into the public outcome summary stored inside {@link ChildWaitResult}. */
    private ChildOutcomeSummary toOutcomeSummary(StoredRun stored) {
        String summary = stored.state() == RunState.COMPLETED ? extractSummaryText(stored) : null;
        String errorMessage = stored.errorMessage() == null
                ? null
                : SensitiveDataSanitizer.sanitizeDiagnostic(stored.errorMessage(), MAX_ERROR_LENGTH);
        return new ChildOutcomeSummary(
                stored.key(),
                stored.state(),
                summary,
                stored.terminalResultJson(),
                errorMessage);
    }

    /** Maps a durable run record into a bounded public {@link ChildRunResult}. */
    private ChildRunResult<?> toChildRunResult(StoredRun stored) {
        String summary = stored.state() == RunState.COMPLETED ? extractSummaryText(stored) : null;
        JaException failure = buildFailure(stored);
        return new ChildRunResult<>(
                stored.key(),
                stored.state(),
                summary,
                stored.terminalResultJson(),
                stored.accounting().consumedUsage(),
                failure);
    }

    /** Extracts only visible assistant text for the child's final entry without loading attachments. */
    private String extractSummaryText(StoredRun stored) {
        String finalEntryId = stored.finalEntryId();
        if (finalEntryId == null) {
            return null;
        }
        try {
            SessionReadView view = sessionStore.readActive(stored.sessionKey());
            List<SessionEntry> entries = view.activeEntries();
            for (int index = entries.size() - 1; index >= 0; index--) {
                SessionEntry entry = entries.get(index);
                if (!finalEntryId.equals(entry.id()) || entry.type() != EntryType.MESSAGE) {
                    continue;
                }
                Message message = MessageCodec.fromJson(omitAttachments(entry.payload()), null);
                if (message instanceof AssistantMessage assistant) {
                    return assistant.text();
                }
                return null;
            }
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to decode summary text for child run {}: {}",
                    stored.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
        return null;
    }

    /** Reconstructs a safe typed failure descriptor from persisted terminal error metadata. */
    private static JaException buildFailure(StoredRun stored) {
        if (stored.state() == RunState.COMPLETED || !stored.state().isTerminal()) {
            return null;
        }
        String message = stored.errorMessage() == null || stored.errorMessage().isBlank()
                ? (stored.state() == RunState.CANCELLED ? "Child run cancelled" : "Child run failed")
                : SensitiveDataSanitizer.sanitizeDiagnostic(stored.errorMessage(), MAX_ERROR_LENGTH);
        if (stored.state() == RunState.CANCELLED) {
            return JaException.cancelled(message);
        }
        String code = stored.errorCode();
        if (code != null) {
            for (JaErrorCode value : JaErrorCode.values()) {
                if (value.name().equals(code) || value.code().equals(code)) {
                    return JaException.of(value, false, null, null, message, null);
                }
            }
        }
        return JaException.internalError(message, null);
    }

    /** Prepends an explicit background summary block while preserving all task content blocks. */
    private static UserMessage composeTaskMessage(ChildRunRequest<?> request) {
        String background = request.backgroundSummary();
        if (background == null || background.isBlank()) {
            return request.task();
        }
        List<ContentBlock> blocks = new ArrayList<>(request.task().content().size() + 1);
        blocks.add(TextContent.of("Background summary:\n" + background));
        blocks.addAll(request.task().content());
        return new UserMessage(blocks, request.task().timestamp());
    }

    /** Derives a bounded display title from the first text block of the delegated task. */
    private static String childTitle(UserMessage task) {
        for (ContentBlock block : task.content()) {
            if (block instanceof TextContent text) {
                String normalized = text.text().strip().replaceAll("\\s+", " ");
                if (!normalized.isEmpty()) {
                    String prefix = "Subtask: ";
                    int available = MAX_TITLE_LENGTH - prefix.length();
                    if (normalized.length() <= available) {
                        return prefix + normalized;
                    }
                    return prefix + normalized.substring(0, available - 3) + "...";
                }
            }
        }
        return "Subtask";
    }

    /**
     * Computes the deterministic SHA-256 fingerprint for a registered {@link RunProfile} by
     * delegating directly to {@link RunFingerprints#profile(RunProfile)}.
     */
    static String computeRegisteredProfileFingerprint(RunProfile profile) {
        return RunFingerprints.profile(profile);
    }

    /** Converts a duration to nanoseconds without overflowing {@code long}. */
    private static long safeToNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    /** Removes active tracking and releases cancellation registrations exactly once. */
    private void cleanupChild(RunKey childRunKey, ActiveChild active) {
        if (!active.cleaned.compareAndSet(false, true)) {
            return;
        }
        activeChildren.remove(childRunKey, active);
        closeRegistration(active.liveCancelRegistration);
        closeRegistration(active.explicitCancelRegistration);
        closeCancellation(active.childCancellation);
        active.notifyDone();
    }

    /** Publishes child terminal completion to the runtime hook without masking the child result. */
    private void safeNotifyChildEnded(RunKey parentRun, ChildRunResult<?> outcome) {
        if (outcome == null || !outcome.terminalState().isTerminal()) {
            return;
        }
        String rawCode = outcome.failure() == null ? null : outcome.failure().code();
        String errorCode = rawCode == null || rawCode.isBlank() ? null : rawCode;
        try {
            adapter.onChildRunEnded(parentRun, outcome.childRunKey(), outcome.terminalState(), errorCode);
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Child-run completion callback failed for child {}: {}",
                    outcome.childRunKey().runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /**
     * Separates graceful shutdown interruption from genuine durable business cancellation so
     * runtime shutdown leaves recoverable {@code ACCEPTED}/{@code RUNNING}/{@code SUSPENDED} child
     * records intact instead of persisting spurious {@code CANCELLED} states.
     */
    private void forwardParentCancellation(
            RunKey parentRun,
            RunKey childRunKey,
            CancellationTokenSource childCancellation,
            String reason) {
        if (adapter.isShutdownCancellation(parentRun)) {
            adapter.interruptLocalForShutdown(childRunKey, reason);
            childCancellation.cancel(reason);
            return;
        }
        childCancellation.cancel(reason);
        safeRequestCancel(
                parentRun,
                childRunKey,
                "subrun-parent-cancel:" + childRunKey.runId(),
                reason);
        safeAbortRun(childRunKey, reason);
        adapter.cancelLocalRun(childRunKey, reason);
    }

    /**
     * Authoritatively resolves a failed child completion stage across the three durable outcomes:
     * confirmed durable terminal restores the typed {@link ChildRunResult} (and emits
     * {@code SubRunEnded}); confirmed non-terminal or missing/unreadable durable records propagate
     * {@code C0409} without fabricating a terminal state or emitting {@code SubRunEnded}.
     */
    private <T> void handleChildStageFailure(
            RunKey parentRun,
            RunKey childRunKey,
            ActiveChild active,
            OutputContract<T> output,
            Throwable error,
            CompletableFuture<ChildRunResult<T>> managedStage) {
        Throwable root = unwrap(error);
        Optional<StoredRun> storedOpt;
        try {
            storedOpt = lookupRun(childRunKey);
        } catch (RuntimeException lookupError) {
            LOGGER.debug(
                    "Unable to verify durable terminal state for child run {}: {}",
                    childRunKey.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(lookupError), 256));
            cleanupChild(childRunKey, active);
            JaException unknown = toUnresolvedOutcomeException(childRunKey, root);
            unknown.addSuppressed(lookupError);
            managedStage.completeExceptionally(unknown);
            return;
        }
        if (storedOpt.isEmpty()) {
            cleanupChild(childRunKey, active);
            managedStage.completeExceptionally(JaException.runAdmissionOutcomeUnknown(
                    "Child run '" + childRunKey.runId()
                            + "' durable record is missing after failure; reconcile before retrying",
                    root));
            return;
        }
        StoredRun stored = storedOpt.get();
        if (!stored.state().isTerminal()) {
            cleanupChild(childRunKey, active);
            managedStage.completeExceptionally(toUnresolvedOutcomeException(childRunKey, root));
            return;
        }
        ChildRunResult<T> resolved = resolveTerminalChildResult(stored, output);
        cleanupChild(childRunKey, active);
        safeNotifyChildEnded(parentRun, resolved);
        managedStage.complete(resolved);
    }

    /**
     * Persists a child admission while reconciling ambiguous post-write storage failures against
     * durable operation and run records so callers never blindly retry with a fresh key.
     */
    private ChildAdmissionOutcome admitChildRunDurably(
            ChildRunAdmission admission,
            RunKey parentRun,
            RunKey childRunKey,
            String operationKey,
            String requestFingerprint,
            ExecutionFence fence,
            ChildRunRequest<?> request) {
        try {
            Optional<CommitResult> admitted = runStore.admitChildRun(admission);
            if (admitted.isEmpty()) {
                return ChildAdmissionOutcome.CAPACITY_REJECTED;
            }
            if (admitted.get().idempotentReplay()) {
                return new ChildAdmissionOutcome.Replayed(admitted.get().run());
            }
            return ChildAdmissionOutcome.ADMITTED_NOW;
        } catch (RuntimeException error) {
            if (isDefinitivePreCommitAdmissionFailure(error)) {
                throw error;
            }
            return reconcileAmbiguousAdmission(
                    admission,
                    parentRun,
                    childRunKey,
                    operationKey,
                    requestFingerprint,
                    fence,
                    request,
                    error);
        }
    }

    /**
     * Reconciles an ambiguous {@code admitChildRun} failure by verifying idempotency fingerprint
     * and parent ownership; recovers only this attempt's live {@code ACCEPTED} fence or a confirmed
     * terminal child, failing closed with {@code C0409} for every other state.
     */
    private ChildAdmissionOutcome reconcileAmbiguousAdmission(
            ChildRunAdmission admission,
            RunKey parentRun,
            RunKey childRunKey,
            String operationKey,
            String requestFingerprint,
            ExecutionFence fence,
            ChildRunRequest<?> request,
            RuntimeException error) {
        Optional<StoredOperation> existingOp;
        Optional<StoredRun> foundOpt;
        try {
            existingOp = runStore.findOperation(admission.snapshot().key(), operationKey);
            foundOpt = lookupRun(childRunKey);
            if (request.operationKey() != null) {
                // A legacy retry may use a random child partition and a different generated run
                // id. Locate its original binding before deciding whether the fingerprint conflicts.
                Optional<ChildOperationBinding> binding = findChildOperation(parentRun, request);
                if (binding.isPresent()) {
                    existingOp = Optional.of(binding.get().operation());
                    foundOpt = Optional.of(binding.get().run());
                }
            }
        } catch (RuntimeException lookupError) {
            throw admissionOutcomeUnknown(childRunKey, operationKey, error, lookupError);
        }
        if (existingOp.isPresent() && !matchesChildRequest(
                parentRun,
                request,
                requestFingerprint,
                existingOp.get(),
                foundOpt.orElse(null))) {
            throw new SessionConflictException(
                    admission.snapshot().key().sessionId(),
                    "Operation key '" + operationKey
                            + "' was already bound with a different request fingerprint");
        }
        if (existingOp.isPresent() && !childRunKey.runId().equals(existingOp.get().runId())) {
            throw admissionOutcomeUnknown(childRunKey, operationKey, error, null);
        }
        if (foundOpt.isPresent()) {
            StoredRun found = foundOpt.get();
            if (!parentRun.sessionId().equals(found.parentSessionId())
                    || !parentRun.runId().equals(found.parentRunId())) {
                throw new SessionConflictException(
                        admission.snapshot().key().sessionId(),
                        "Child run '" + childRunKey.runId()
                                + "' is bound to a different parent run");
            }
            ExecutionFence storedFence = found.fence();
            boolean ownedByThisAttempt = found.runId().equals(childRunKey.runId())
                    && found.state() == RunState.ACCEPTED
                    && storedFence != null
                    && storedFence.matches(fence.ownerId(), fence.generation())
                    && !storedFence.isExpiredAt(clock.instant());
            if (ownedByThisAttempt) {
                LOGGER.debug(
                        "Recovered ambiguously acknowledged admission for child run {} owned by this attempt; proceeding to handoff",
                        found.runId());
                return ChildAdmissionOutcome.ADMITTED_NOW;
            }
            if (found.state().isTerminal()) {
                return new ChildAdmissionOutcome.AlreadyTerminal(found);
            }
        }
        throw admissionOutcomeUnknown(childRunKey, operationKey, error, null);
    }

    /**
     * Decodes a confirmed terminal durable run record into a typed {@link ChildRunResult},
     * tolerating absent final messages or usage snapshots.
     */
    private <T> ChildRunResult<T> resolveTerminalChildResult(
            StoredRun stored, OutputContract<T> output) {
        AgentResult<T> resolvedResult = adapter.resolveTerminalRun(stored, output);
        String summary = resolvedResult.finalMessage() != null
                ? resolvedResult.finalMessage().text()
                : (stored.state() == RunState.COMPLETED ? extractSummaryText(stored) : null);
        Usage usage = resolvedResult.usage() != null
                ? resolvedResult.usage()
                : stored.accounting().consumedUsage();
        return new ChildRunResult<>(
                stored.key(),
                stored.state(),
                summary,
                resolvedResult.value(),
                usage,
                resolvedResult.failure());
    }

    /** Builds a {@code C0409} exception preserving both the write failure and any lookup failure. */
    private static JaException admissionOutcomeUnknown(
            RunKey childRunKey,
            String operationKey,
            RuntimeException cause,
            RuntimeException suppressed) {
        JaException unknown = JaException.runAdmissionOutcomeUnknown(
                "Child run '" + childRunKey.runId()
                        + "' admission transaction outcome is unknown (operationKey='"
                        + operationKey + "'); reconcile before retrying",
                cause);
        if (suppressed != null) {
            unknown.addSuppressed(suppressed);
        }
        return unknown;
    }

    /**
     * Identifies deterministic pre-commit rejection errors that cannot represent an ambiguous
     * committed child-admission transaction.
     */
    private static boolean isDefinitivePreCommitAdmissionFailure(RuntimeException error) {
        if (error instanceof SessionConflictException
                || error instanceof SessionNotFoundException
                || error instanceof SessionBusyException) {
            return true;
        }
        if (error instanceof JaException ja) {
            return switch (ja.errorCode()) {
                case INVALID_ARGUMENT,
                        EXECUTION_REJECTED,
                        SUSPENSION_CONFLICT,
                        BUDGET_EXCEEDED,
                        CANCELLED -> true;
                default -> false;
            };
        }
        return false;
    }

    /** Outcome of durable child admission after reconciling ambiguous store failures. */
    private sealed interface ChildAdmissionOutcome
            permits ChildAdmissionOutcome.AdmittedNow,
                    ChildAdmissionOutcome.CapacityRejected,
                    ChildAdmissionOutcome.AlreadyTerminal,
                    ChildAdmissionOutcome.Replayed {
        ChildAdmissionOutcome ADMITTED_NOW = new AdmittedNow();
        ChildAdmissionOutcome CAPACITY_REJECTED = new CapacityRejected();

        record AdmittedNow() implements ChildAdmissionOutcome {
        }

        record CapacityRejected() implements ChildAdmissionOutcome {
        }

        record AlreadyTerminal(StoredRun run) implements ChildAdmissionOutcome {
        }

        record Replayed(StoredRun run) implements ChildAdmissionOutcome {
        }
    }

    /**
     * Falls back to a durable {@code requestCancel} when a non-shutdown start failure had no cached
     * child session, and converts any missing or non-terminal durable child into {@code C0409}.
     */
    private void verifyOrCancelFailedChildStart(
            RunKey parentRun, RunKey childRunKey, String childRunId, RuntimeException error) {
        try {
            Optional<StoredRun> durable = lookupRun(childRunKey);
            if (durable.isPresent() && !durable.get().state().isTerminal()) {
                try {
                    runStore.requestCancel(new CancelRequest(
                            childRunKey,
                            "subrun-start-failed:" + childRunId,
                            "subrun:" + parentRun.runId(),
                            "Failed to start child run"));
                } catch (RuntimeException cancelError) {
                    LOGGER.warn(
                            "Failed fallback durable cancel for child run {}: {}",
                            childRunKey.runId(),
                            SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(cancelError), 256));
                    error.addSuppressed(cancelError);
                }
                durable = lookupRun(childRunKey);
            }
            if (durable.isEmpty() || !durable.get().state().isTerminal()) {
                throw JaException.runAdmissionOutcomeUnknown(
                        "Child run '" + childRunKey.runId()
                                + "' failed to start and remains non-terminal or missing; reconcile before retrying",
                        error);
            }
        } catch (JaException ja) {
            if (ja.errorCode() == JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN) {
                throw ja;
            }
            JaException unknown = JaException.runAdmissionOutcomeUnknown(
                    "Child run '" + childRunKey.runId()
                            + "' failed to start and durable outcome could not be verified; reconcile before retrying",
                    error);
            unknown.addSuppressed(ja);
            throw unknown;
        } catch (RuntimeException lookupError) {
            JaException unknown = JaException.runAdmissionOutcomeUnknown(
                    "Child run '" + childRunKey.runId()
                            + "' failed to start and durable outcome could not be verified; reconcile before retrying",
                    error);
            unknown.addSuppressed(lookupError);
            throw unknown;
        }
    }

    /** Preserves {@code C0409} directly or wraps other unresolved failures as {@code C0409}. */
    private static JaException toUnresolvedOutcomeException(RunKey childRunKey, Throwable root) {
        if (root instanceof JaException ja
                && ja.errorCode() == JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN) {
            return ja;
        }
        return JaException.runAdmissionOutcomeUnknown(
                "Child run '" + childRunKey.runId()
                        + "' finished with unresolved outcome: "
                        + SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(root), MAX_ERROR_LENGTH),
                root);
    }

    /**
     * Persists a durable cancellation request independent of whether the child session is locally
     * cached, logging and returning {@code null} if the store write fails.
     */
    private CancelResult safeRequestCancel(
            RunKey parentRun, RunKey childRunKey, String operationKey, String reason) {
        try {
            return runStore.requestCancel(new CancelRequest(
                    childRunKey, operationKey, "subrun:" + parentRun.runId(), reason));
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed durable cancel request for child run {}: {}",
                    childRunKey.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            return null;
        }
    }

    /** Returns {@code true} only when durable state confirms the child reached {@code CANCELLED}. */
    private boolean isConfirmedTerminalCancelled(RunKey childRunKey, CancelResult cancelResult) {
        if (cancelResult != null && cancelResult.terminal()) {
            return cancelResult.state() == RunState.CANCELLED;
        }
        try {
            return lookupRun(childRunKey)
                    .map(stored -> stored.state() == RunState.CANCELLED)
                    .orElse(false);
        } catch (RuntimeException lookupError) {
            LOGGER.debug(
                    "Unable to confirm terminal cancellation for child run {}: {}",
                    childRunKey.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(lookupError), 256));
            return false;
        }
    }

    /** Requests durable cancellation without masking the caller's original failure path. */
    private void safeAbortRun(RunKey childRunKey, String reason) {
        try {
            adapter.abortRun(childRunKey, reason);
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to abort child run {}: {}",
                    childRunKey.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Returns a non-blank cancellation message. */
    private static String cancelMessage(String reason) {
        return reason == null || reason.isBlank() ? "Parent run cancelled" : reason;
    }

    /** Reads a string field from JSON when present. */
    private static String optionalString(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return value instanceof JsonString string ? string.value() : null;
    }

    /** Unwraps completion wrappers to inspect the underlying failure cause. */
    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** Returns a concise fallback diagnostic message. */
    private static String safeMessage(Throwable error) {
        if (error == null) {
            return "Unknown failure";
        }
        Throwable root = unwrap(error);
        String message = root.getMessage();
        return message == null || message.isBlank() ? root.getClass().getSimpleName() : message;
    }

    /** Closes a cancellation source while keeping cleanup failures non-fatal. */
    private static void closeCancellation(CancellationTokenSource cancellation) {
        try {
            cancellation.close();
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to close child cancellation source: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Closes a registration handle while keeping cleanup failures non-fatal. */
    private static void closeRegistration(AutoCloseable registration) {
        if (registration == null) {
            return;
        }
        try {
            registration.close();
        } catch (Exception error) {
            LOGGER.debug(
                    "Failed to close cancellation registration: {}",
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /** Active in-memory child tracking record owning linked cancellation and waiter notifications. */
    private static final class ActiveChild {
        private final RunKey parentRun;
        private final CancellationTokenSource childCancellation;
        private final AutoCloseable explicitCancelRegistration;
        private final AutoCloseable liveCancelRegistration;
        private final AtomicBoolean cleaned = new AtomicBoolean();
        private final Set<Runnable> doneListeners = ConcurrentHashMap.newKeySet();

        /** Creates one active child tracking entry. */
        private ActiveChild(
                RunKey parentRun,
                CancellationTokenSource childCancellation,
                AutoCloseable explicitCancelRegistration,
                AutoCloseable liveCancelRegistration) {
            this.parentRun = parentRun;
            this.childCancellation = childCancellation;
            this.explicitCancelRegistration = explicitCancelRegistration;
            this.liveCancelRegistration = liveCancelRegistration;
        }

        /** Registers a callback triggered when this child terminates; fires immediately if already done. */
        private AutoCloseable onDone(Runnable listener) {
            doneListeners.add(listener);
            if (cleaned.get() && doneListeners.remove(listener)) {
                listener.run();
                return () -> {
                    // Already fired.
                };
            }
            return () -> doneListeners.remove(listener);
        }

        /** Notifies and releases all waiting listeners once after cleanup. */
        private void notifyDone() {
            for (Runnable listener : doneListeners) {
                if (doneListeners.remove(listener)) {
                    try {
                        listener.run();
                    } catch (RuntimeException error) {
                        LOGGER.debug("Waiter wakeup listener failed", error);
                    }
                }
            }
        }
    }
}
