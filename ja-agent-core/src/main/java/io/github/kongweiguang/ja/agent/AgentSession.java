/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
import io.github.kongweiguang.ja.agent.delivery.LiveRunEvent;
import io.github.kongweiguang.ja.agent.execution.internal.ExecutionSegment;
import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.execution.internal.RunDispatcher;
import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;
import io.github.kongweiguang.ja.agent.execution.internal.RunReconciler;
import io.github.kongweiguang.ja.agent.execution.internal.SegmentLease;
import io.github.kongweiguang.ja.agent.execution.internal.StoredRunResultResolver;
import io.github.kongweiguang.ja.agent.execution.internal.ToolBatchPreflight;
import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.agent.internal.SessionLifecycle;
import io.github.kongweiguang.ja.agent.profile.AccessScope;
import io.github.kongweiguang.ja.agent.profile.ProfileCeiling;
import io.github.kongweiguang.ja.agent.profile.ResolvedRunProfile;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfileResolver;
import io.github.kongweiguang.ja.agent.run.ProfileRunRequest;
import io.github.kongweiguang.ja.agent.store.CancelRequest;
import io.github.kongweiguang.ja.agent.store.CancelResult;
import io.github.kongweiguang.ja.agent.store.RunStatus;
import io.github.kongweiguang.ja.agent.subrun.SubRunExecutor;
import io.github.kongweiguang.ja.agent.suspension.ApprovalConstraints;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.ContextUsage;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.context.TokenEstimator;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RecoveryValidationResult;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.governance.BudgetTracker;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.governance.RunBudget;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeDisposition;
import io.github.kongweiguang.ja.agent.execution.intent.OutcomeResolutionRequest;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunOptions;
import io.github.kongweiguang.ja.agent.run.RunRequest;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentRef;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentResolver;
import io.github.kongweiguang.ja.agent.session.attachment.AttachmentWriter;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.context.CompactionPayload;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.internal.FollowUpQueue;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.session.OperationKeys;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.RunEventJournal;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.store.SessionStore;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.command.StartRunCommand;
import io.github.kongweiguang.ja.agent.internal.SteeringQueue;
import io.github.kongweiguang.ja.agent.session.attachment.StoredAttachment;
import io.github.kongweiguang.ja.agent.store.StoredOperation;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.SuspensionStore;
import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.subrun.ChildRunRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCallContext;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolOutputProjector;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.tool.ToolResultProjections;
import io.github.kongweiguang.ja.agent.tool.ToolUpdateSink;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.media.ValidatedAttachment;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonBoolean;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.json.JsonValue;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.model.ContentBlock;
import io.github.kongweiguang.ja.ai.model.DocumentContent;
import io.github.kongweiguang.ja.ai.model.ImageContent;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.PromptCachePolicy;
import io.github.kongweiguang.ja.ai.model.SystemMessage;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ThinkingLevel;
import io.github.kongweiguang.ja.ai.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Focused Ja 1.0 session facade backed by {@link SessionLifecycle} permits, unified generic
 * {@link AgentRun} handles, durable store ports, and the single {@link RunEngine}.
 *
 * <p>Collaborators are injected through {@link SessionDependencies} so the session stays decoupled
 * from {@code AgentRuntime} internals. Terminal runs live in a bounded 64-entry LRU cache without
 * auxiliary contract maps, and manual compaction acquires an {@link AutoCloseable}
 * {@link SessionLifecycle.SessionPermit} so initialization or summarization errors can never leak
 * the session slot.
 *
 * @author kongweiguang
 */
public final class AgentSession implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(AgentSession.class);
    private static final int MAX_CACHED_TERMINAL_RUNS = 64;
    private static final int MAX_DIAGNOSTIC_CHARS = 256;
    private static final int MAX_ABORT_CAS_ATTEMPTS = 3;
    private static final String COMPACT_OPERATION_PREFIX = "ja-compact:";
    private static final String MANUAL_COMPACTION_KIND = "manual_compaction";
    private static final Duration COMPACTION_REPLAY_WAIT_CAP = Duration.ofSeconds(30L);
    private static final long COMPACTION_REPLAY_POLL_MILLIS = 25L;
    private static final int MAX_INIT_FAILURE_RETRIES = 6;
    private static final long INIT_FAILURE_RETRY_BASE_MILLIS = 150L;
    private static final long INIT_FAILURE_RETRY_MAX_MILLIS = 3_000L;

    private final SessionKey key;
    private final SessionDependencies deps;
    private final SessionLifecycle lifecycle;
    private final ContextManager contextManager;
    private final SteeringQueue steeringQueue;
    private final FollowUpQueue followUpQueue;
    private final SteeringQueue deferredSteeringQueue;
    private final FollowUpQueue deferredFollowUpQueue;
    private final DefaultAgentRun.CommandPort runCommandPort = new SessionRunCommandPort();

    private final Object stateLock = new Object();
    /** Access-ordered LRU cache holding only terminal run handles. */
    private final LinkedHashMap<String, DefaultAgentRun<?>> terminalCache =
            new LinkedHashMap<>(MAX_CACHED_TERMINAL_RUNS + 1, 0.75f, true);
    /** Live handles for runs waiting on a durable suspension batch, pinned outside terminal LRU. */
    private final Map<String, DefaultAgentRun<?>> suspendedRunsById = new LinkedHashMap<>();
    /** Non-terminal handles retained for reconciliation (e.g. ambiguous start/dispatch, replay). */
    private final Map<String, DefaultAgentRun<?>> reconcilableRunsById = new LinkedHashMap<>();
    /** All non-terminal observer handles per runId so every caller converges on one terminal result. */
    private final Map<String, List<DefaultAgentRun<?>>> observersByRunId = new LinkedHashMap<>();
    /** Deferred wakeup/cancel markers recorded while an exiting segment still holds the session permit. */
    private final Map<String, EnumSet<PendingSignal>> pendingSignals = new LinkedHashMap<>();
    private final Map<String, String> pendingAbortReasons = new LinkedHashMap<>();
    private final Map<String, Integer> initFailureRetryCounts = new LinkedHashMap<>();
    private final Map<String, RunAccounting> carriedCompactionAccounting = new LinkedHashMap<>();
    private final Map<String, ExecutionSegment> latestPublishedSegmentByRunId = new LinkedHashMap<>();
    private PendingCommandAck pendingCommandAck;
    private DefaultAgentRun<?> activeRun;
    private SessionLifecycle.SessionPermit activePermit;
    private ExecutionSegment activeSegment;
    private String commandBoundaryClosedRunId;
    private String commandQueuesFinishedRunId;
    private String commandQueuesOwnerRunId;
    private final List<AtomicBoolean> activeCompactShutdowns = new ArrayList<>();
    /** Set under {@link #stateLock} once shutdown starts so late registrations settle immediately. */
    private boolean closingOrClosed;
    /** Guards admitted-child facade handoffs from eviction before permit acquisition completes. */
    private int evictionPins;

    /** Deferred per-run signals replayed once the active segment releases its local permit. */
    private enum PendingSignal {
        RESUME_READY,
        CHECK_CHILD_WAIT,
        ABORT_AFTER_PARK
    }

    /** Callback accepting a durably admitted child run when no run permit is immediately available. */
    @FunctionalInterface
    interface PendingChildScheduler {
        /** Schedules {@code admission} to be dispatched once a run permit is released. */
        <T> CompletionStage<io.github.kongweiguang.ja.agent.subrun.ChildRunResult<T>> enqueue(
                io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission admission,
                RunProfileSnapshot effectiveProfile,
                OutputContract<T> output,
                CancellationTokenSource childCancellation);
    }

    /** Callback enqueuing a deferred READY or operator-resolved run when no permit is free. */
    @FunctionalInterface
    interface PendingResumeScheduler {
        /** Enqueues {@code runKey} into the runtime's deduplicated pending-resume queue. */
        void enqueue(RunKey runKey);

        /** Schedules a delayed retry for {@code runKey} after a transient failure. */
        default void scheduleRetry(RunKey runKey, long delayMillis) {
            enqueue(runKey);
        }
    }

    /**
     * Explicit package-private collaborator bundle decoupling {@link AgentSession} from
     * {@code AgentRuntime} internals.
     *
     * @author kongweiguang
     */
    record SessionDependencies(
            SessionStore sessionStore,
            RunExecutionStore runStore,
            SuspensionStore suspensionStore,
            RunEventJournal eventJournal,
            LiveEventChannel liveEventChannel,
            long streamEpoch,
            SuspensionService suspensionService,
            RecoveryValidator recoveryValidator,
            SubRunExecutor subRunExecutor,
            RunEngine runEngine,
            RunDispatcher runDispatcher,
            RunReconciler runReconciler,
            StoredRunResultResolver resultResolver,
            CompactionStrategy compactionStrategy,
            ContextPolicy contextPolicy,
            TokenEstimator tokenEstimator,
            ProviderRegistry providerRegistry,
            AttachmentPolicy attachmentPolicy,
            RunProfileResolver profileResolver,
            RunProfile defaultProfile,
            String defaultProfileId,
            ProfileCeiling profileCeiling,
            int maxTurns,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Supplier<ToolCatalog> toolCatalogSupplier,
            ApprovalPolicy approvalPolicy,
            String systemPrompt,
            List<PromptSection> basePromptSections,
            Function<List<PromptSection>, List<PromptSection>> promptSectionsResolver,
            Function<RunProfile, RunEngine.TurnCatalogSnapshot> turnCatalogSnapshotSupplier,
            Integer maxTokens,
            Double temperature,
            PendingQueuePolicy pendingQueuePolicy,
            List<AgentMiddleware> middlewares,
            ExecutorService executor,
            Clock clock,
            String instanceId,
            Duration leaseDuration,
            Duration shutdownTimeout,
            Consumer<AgentSession> closeListener,
            Consumer<RunKey> onRunParkedCallback,
            ExecutionAdmissionController admissionController,
            BooleanSupplier acceptsNewWork,
            PendingChildScheduler pendingChildScheduler,
            PendingResumeScheduler pendingResumeScheduler,
            Runnable beginAdmission,
            Runnable endAdmission,
            CostEstimator costEstimator,
            Duration ttftTimeout,
            ToolOutputProjector toolOutputProjector,
            ScheduledExecutorService compactionDeadlineScheduler,
            OperationalMetrics operationalMetrics,
            ToLongFunction<RunKey> liveSequenceAllocator,
            Consumer<RunKey> liveSequenceReleaser,
            DefaultAgentRun.LiveEventPublisher liveEnvelopePublisher,
            Consumer<RunKey> cancelScheduledDeadlines) {
        /** Validates required collaborators and snapshots the middleware list defensively. */
        SessionDependencies {
            Objects.requireNonNull(sessionStore, "sessionStore");
            Objects.requireNonNull(runStore, "runStore");
            Objects.requireNonNull(suspensionStore, "suspensionStore");
            Objects.requireNonNull(eventJournal, "eventJournal");
            Objects.requireNonNull(suspensionService, "suspensionService");
            Objects.requireNonNull(recoveryValidator, "recoveryValidator");
            Objects.requireNonNull(subRunExecutor, "subRunExecutor");
            Objects.requireNonNull(runEngine, "runEngine");
            Objects.requireNonNull(runDispatcher, "runDispatcher");
            Objects.requireNonNull(runReconciler, "runReconciler");
            Objects.requireNonNull(resultResolver, "resultResolver");
            Objects.requireNonNull(compactionStrategy, "compactionStrategy");
            Objects.requireNonNull(contextPolicy, "contextPolicy");
            Objects.requireNonNull(tokenEstimator, "tokenEstimator");
            Objects.requireNonNull(providerRegistry, "providerRegistry");
            Objects.requireNonNull(attachmentPolicy, "attachmentPolicy");
            Objects.requireNonNull(profileResolver, "profileResolver");
            defaultProfileId = defaultProfileId == null || defaultProfileId.isBlank()
                    ? "default"
                    : defaultProfileId;
            profileCeiling = profileCeiling == null
                    ? ProfileCeiling.unrestricted()
                    : profileCeiling;
            if (maxTurns <= 0) {
                throw JaException.invalidArgument("maxTurns must be positive");
            }
            Objects.requireNonNull(contractResolver, "contractResolver");
            Objects.requireNonNull(toolCatalogSupplier, "toolCatalogSupplier");
            Objects.requireNonNull(approvalPolicy, "approvalPolicy");
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
            basePromptSections = basePromptSections == null ? List.of() : List.copyOf(basePromptSections);
            Objects.requireNonNull(promptSectionsResolver, "promptSectionsResolver");
            Objects.requireNonNull(turnCatalogSnapshotSupplier, "turnCatalogSnapshotSupplier");
            pendingQueuePolicy = pendingQueuePolicy == null
                    ? PendingQueuePolicy.defaults()
                    : pendingQueuePolicy;
            middlewares = middlewares == null ? List.of() : List.copyOf(middlewares);
            Objects.requireNonNull(executor, "executor");
            Objects.requireNonNull(clock, "clock");
            if (instanceId == null || instanceId.isBlank()) {
                throw JaException.invalidArgument("instanceId cannot be blank");
            }
            Objects.requireNonNull(leaseDuration, "leaseDuration");
            Objects.requireNonNull(shutdownTimeout, "shutdownTimeout");
            Objects.requireNonNull(closeListener, "closeListener");
            onRunParkedCallback = onRunParkedCallback == null ? runKey -> {
                // No-op when caller does not attach a post-park hook.
            } : onRunParkedCallback;
            Objects.requireNonNull(admissionController, "admissionController");
            acceptsNewWork = acceptsNewWork == null ? () -> true : acceptsNewWork;
            pendingResumeScheduler = pendingResumeScheduler == null ? runKey -> {
                // Optional hook omitted.
            } : pendingResumeScheduler;
            beginAdmission = beginAdmission == null ? () -> {
                // Optional barrier omitted.
            } : beginAdmission;
            endAdmission = endAdmission == null ? () -> {
                // Optional barrier omitted.
            } : endAdmission;
            costEstimator = costEstimator == null ? CostEstimator.none() : costEstimator;
            operationalMetrics = operationalMetrics == null
                    ? OperationalMetrics.noop()
                    : operationalMetrics;
            AtomicLong fallbackCounter = new AtomicLong();
            liveSequenceAllocator = liveSequenceAllocator == null
                    ? ignored -> fallbackCounter.incrementAndGet()
                    : liveSequenceAllocator;
            liveSequenceReleaser = liveSequenceReleaser == null
                    ? ignored -> {
                        // Optional live-sequence cleanup omitted.
                    }
                    : liveSequenceReleaser;
            cancelScheduledDeadlines = cancelScheduledDeadlines == null
                    ? ignored -> {
                        // Optional HITL deadline cancellation omitted.
                    }
                    : cancelScheduledDeadlines;
        }
    }

    /** Creates a session facade whose durable history remains owned by the configured store ports. */
    AgentSession(SessionKey key, SessionDependencies deps) {
        this.key = Objects.requireNonNull(key, "key");
        this.deps = Objects.requireNonNull(deps, "deps");
        this.lifecycle = new SessionLifecycle(key.sessionId(), deps.clock());
        this.contextManager = new ContextManager(deps.tokenEstimator());
        this.steeringQueue = new SteeringQueue(deps.pendingQueuePolicy());
        this.followUpQueue = new FollowUpQueue(deps.pendingQueuePolicy());
        this.deferredSteeringQueue = new SteeringQueue(deps.pendingQueuePolicy());
        this.deferredFollowUpQueue = new FollowUpQueue(deps.pendingQueuePolicy());
    }

    /** Returns the full tenant-, user-, and session-scoped identity key. */
    public SessionKey key() {
        return key;
    }

    /** Returns the session identifier string. */
    public String sessionId() {
        return key.sessionId();
    }

    /**
     * Admits and starts a plain-text or structured run, enforcing idempotency on
     * {@link RunRequest#operationKey()}, narrowing options against the resolved {@link RunProfile},
     * pre-validating attachments once, acquiring bounded blocking admission <em>before</em> writing
     * to the store so rejected requests leave zero database residual, and transferring ownership of
     * both permits and caller-thread {@link TraceContext} via {@link ExecutionSegment}.
     */
    public <T> AgentRun<T> start(RunRequest<T> request) {
        Objects.requireNonNull(request, "request");
        String operationKey = OperationKeys.requireValidOperationKey(request.operationKey());
        // Defer profile resolution until after the caller-only idempotency check. A retry with a
        // changed or revoked profile id must report the operation conflict, not a lookup fallback.
        return startResolved(
                request.message(),
                operationKey,
                null,
                request.profileId(),
                request.options(),
                request.output());
    }

    /**
     * Admits and starts a run inheriting its registered profile's
     * {@link RunProfile#defaultOutputContractId()} without unsafe generic casts.
     *
     * <p>If the resolved profile declares a default output contract id, the contract must be
     * registered on the runtime so its real schema and fingerprint are persisted from admission
     * through recovery and terminal restoration.
     */
    public AgentRun<?> startWithProfileDefaults(ProfileRunRequest request) {
        Objects.requireNonNull(request, "request");
        String operationKey = OperationKeys.requireValidOperationKey(request.operationKey());
        RunProfile profile = resolveProfile(request.profileId());
        OutputContract<?> defaultContract = resolveProfileDefaultContract(profile);
        return startResolved(
                request.message(),
                operationKey,
                profile,
                request.profileId(),
                request.options(),
                defaultContract);
    }

    /** Resolves a profile's declared default output contract id, failing fast when unregistered. */
    private OutputContract<?> resolveProfileDefaultContract(RunProfile profile) {
        String contractId = profile.defaultOutputContractId();
        if (contractId == null) {
            return null;
        }
        return deps.contractResolver().apply(contractId)
                .orElseThrow(() -> JaException.invalidArgument(
                        "Default OutputContract '" + contractId
                                + "' for profile '" + profile.id() + "' is not registered"));
    }

    /** Shared type-safe start implementation reused by {@link #start} and {@link #startWithProfileDefaults}. */
    /** Starts a run with contract correction policy frozen alongside its durable identity. */
    private <T> AgentRun<T> startResolved(
            UserMessage message,
            String operationKey,
            RunProfile profile,
            String requestedProfileId,
            RunOptions options,
            OutputContract<T> output) {
        RunOptions effectiveOptions = options == null ? RunOptions.empty() : options;
        // Centralize effective output contract selection so (id == null) == (fingerprint == null).
        String contractId = output == null ? null : output.id();
        String contractFingerprint = output == null ? null : output.fingerprint();
        OutputProgress outputProgress = contractId == null
                ? OutputProgress.none()
                : new OutputProgress(contractId, contractFingerprint, 0, null, output.maxCorrectionAttempts());
        String callerFingerprint = RunFingerprints.callerRequest(
                requestedProfileId,
                effectiveOptions,
                outputProgress,
                message,
                effectiveOptions.metadata());

        // Check caller identity before freezing the currently active definition. A compatible
        // hot-update must not make an exact retry fail merely because v2 has different defaults.
        Optional<StoredOperation> existingOp = deps.runStore().findOperation(key, operationKey);
        if (existingOp.isPresent()) {
            StoredOperation bound = existingOp.get();
            Optional<StoredRun> existingRun =
                    deps.runStore().findRun(RunKey.of(key, bound.runId()));
            boolean matches = bound.requestFingerprint().equals(callerFingerprint);
            if (!matches && existingRun.isPresent()) {
                String legacyFingerprint = RunFingerprints.request(
                        existingRun.get().profile(),
                        outputProgress,
                        message,
                        effectiveOptions.metadata());
                matches = bound.requestFingerprint().equals(legacyFingerprint);
            }
            if (!matches) {
                throw new SessionConflictException(
                        key.sessionId(),
                        "Operation key '" + operationKey
                                + "' was already bound with a different request fingerprint");
            }
            if (existingRun.isPresent()) {
                return resolveReplayRun(existingRun.get(), output);
            }
        }

        if (profile == null) {
            profile = resolveProfile(requestedProfileId);
        }
        String requestFingerprint = callerFingerprint;
        RunProfileSnapshot profileSnapshot = freezeEffectiveProfile(profile, effectiveOptions, output);
        ResolvedRunProfile resolvedProfile = ResolvedRunProfile.from(
                profile,
                profileSnapshot,
                deps.approvalPolicy(),
                deps.contextPolicy(),
                deps.maxTurns(),
                deps.profileCeiling(),
                profile);

        // Increment the in-flight admission barrier BEFORE checking acceptsNewWork() so drain()
        // observes every admission attempt that could race with shutdown.
        deps.beginAdmission().run();
        try {
            if (!deps.acceptsNewWork().getAsBoolean()) {
                throw JaException.executionRejected(
                        "Agent runtime is not accepting new runs (draining or closing)");
            }

            Map<AttachmentContent, ValidatedAttachment> validatedBytes =
                    validateAndDecodeAttachments(List.of(message), profileSnapshot.defaultModel());

            // Reconcile any stale locally pinned handles before checking session occupancy.
            reconcileLocalHandles();

            ExecutionAdmissionController.AdmissionPermit runPermit =
                    deps.runDispatcher().acquireBlockingRunPermit(key.tenantId(), CancellationToken.none());
            SessionLifecycle.SessionPermit permit = null;
            boolean transferred = false;
            DefaultAgentRun<T> createdRun = null;
            try {
                // Re-check runtime acceptance AFTER acquiring the blocking permit and BEFORE
                // persisting any new work so drain() can never race past an admission waiter.
                if (!deps.acceptsNewWork().getAsBoolean()) {
                    throw JaException.executionRejected(
                            "Agent runtime is not accepting new runs (draining or closing)");
                }
                permit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
                ensureNoOpenSuspension();
                Instant now = deps.clock().instant();
                SessionSnapshot snapshot = snapshot();
                EntryBatch initialBatch = encodeMessages(
                        List.of(message),
                        snapshot.tipEntryId(),
                        snapshot.version(),
                        now,
                        validatedBytes);
                String firstEntryId = initialBatch.entries().getFirst().id();
                String runId = UUID.randomUUID().toString();
                RunKey runKey = RunKey.of(key, runId);
                ExecutionFence fence = new ExecutionFence(
                        deps.instanceId(), 0L, now.plus(deps.leaseDuration()));

                StoredRun initialRun = new StoredRun(
                        runKey,
                        RunState.ACCEPTED,
                        ExecutionPhase.PREPARE_TURN,
                        0L,
                        fence,
                        firstEntryId,
                        null,
                        profileSnapshot,
                        RunAccounting.ZERO,
                        contractId,
                        contractFingerprint,
                        null,
                        null,
                        0,
                        null,
                        null,
                        null,
                        now,
                        now,
                        null,
                        null);
                RunCheckpoint initialCheckpoint = new RunCheckpoint(
                        runKey,
                        0L,
                        ExecutionPhase.PREPARE_TURN,
                        0,
                        firstEntryId,
                        null,
                        null,
                        profileSnapshot,
                        TurnSnapshot.initial(0),
                        RunAccounting.ZERO,
                        outputProgress,
                        PendingQueues.empty());
                List<JournalEventDraft> drafts = List.of(new JournalEventDraft(
                        "run.started",
                        firstEntryId,
                        JsonObject.builder()
                                .put("profileId", profileSnapshot.profileId())
                                .build()));
                StartRunCommand command = new StartRunCommand(
                        key,
                        snapshot.version(),
                        snapshot.tipEntryId(),
                        initialBatch,
                        initialRun,
                        initialCheckpoint,
                        operationKey,
                        requestFingerprint,
                        fence,
                        drafts);
                if (!deps.acceptsNewWork().getAsBoolean()) {
                    throw JaException.executionRejected(
                            "Agent runtime is not accepting new runs (draining or closing)");
                }
                TraceContext traceContext = deps.runDispatcher().captureTraceContext();
                CommitResult committed = deps.runDispatcher().startRunDurably(command);
                if (committed.idempotentReplay()) {
                    return resolveReplayRun(committed.run(), output);
                }

                createdRun = createLiveRun(
                        committed.run().key(),
                        RunState.ACCEPTED,
                        permit.cancellation(),
                        output,
                        profile,
                        profileSnapshot.maxTokens(),
                        profileSnapshot.temperature());
                createdRun.resolvedProfile(resolvedProfile);
                createdRun.fence(committed.run().fence());
                createdRun.onCommittedEvents(committed.appendedEvents());
                createdRun.registerObservers();
                ExecutionFence effectiveFence = committed.run().fence();
                ExecutionSegment segment = new ExecutionSegment(
                        createdRun, effectiveFence, permit, runPermit, traceContext);
                boolean published;
                synchronized (stateLock) {
                    published = tryPublishRunSegmentLocked(createdRun, segment, permit, true);
                }
                if (!published) {
                    settleUnpublishedRunForShutdown(createdRun);
                    throw shutdownObservationError();
                }
                transferred = true;
                dispatchSegment(createdRun, segment);
                return createdRun;
            } finally {
                if (!transferred) {
                    closePermitsSafely(permit, runPermit);
                }
            }
        } finally {
            deps.endAdmission().run();
        }
    }

    /** Convenience entry point starting a plain-text run from raw text. */
    public AgentRun<String> prompt(String text) {
        return start(RunRequest.of(text));
    }

    /** Convenience entry point starting a plain-text run from a user message. */
    public AgentRun<String> prompt(UserMessage message) {
        return start(RunRequest.of(message));
    }

    /** Convenience entry point starting a typed structured-output run. */
    public <T> AgentRun<T> promptStructured(UserMessage message, OutputContract<T> contract) {
        return start(RunRequest.of(message, contract));
    }

    /**
     * Finds a live, suspended, LRU-cached terminal, or durable run handle by run identifier without
     * retaining auxiliary contract maps.
     */
    public Optional<AgentRun<?>> findRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        synchronized (stateLock) {
            DefaultAgentRun<?> live = liveOrSuspendedLocked(runId);
            if (live != null) {
                return Optional.of(live);
            }
            DefaultAgentRun<?> cached = terminalCache.get(runId);
            if (cached != null) {
                return Optional.of(cached);
            }
        }
        Optional<StoredRun> storedOpt = deps.runStore().findRun(RunKey.of(key, runId));
        if (storedOpt.isEmpty()) {
            return Optional.empty();
        }
        StoredRun stored = storedOpt.get();
        OutputContract<?> contract = resolveRegisteredContract(stored);
        if (stored.state().isTerminal()) {
            DefaultAgentRun<?> restored = restoredTerminalRun(stored, contract);
            return Optional.of(restored);
        }
        DefaultAgentRun<?> snapshot;
        boolean settleForShutdown = false;
        synchronized (stateLock) {
            DefaultAgentRun<?> existing = liveOrSuspendedLocked(runId);
            if (existing != null) {
                return Optional.of(existing);
            }
            DefaultAgentRun<?> cached = terminalCache.get(runId);
            if (cached != null) {
                return Optional.of(cached);
            }
            snapshot = DefaultAgentRun.restoredSnapshot(
                    stored, contract, deps.liveEventChannel(), deps.streamEpoch(), deps.clock(), this::abortHandle);
            snapshot.commandPort(runCommandPort);
            wireLiveSequence(snapshot);
            if (closingOrClosed || lifecycle.isClosed()) {
                settleForShutdown = true;
            } else {
                reconcilableRunsById.put(runId, snapshot);
                registerObserverLocked(snapshot);
            }
        }
        if (settleForShutdown) {
            snapshot.failObservation(shutdownObservationError());
        }
        return Optional.of(snapshot);
    }

    /** Reconstructs a terminal run handle with restored {@code finalMessage} and decoded DTO. */
    private <T> DefaultAgentRun<T> restoredTerminalRun(StoredRun stored, OutputContract<T> contract) {
        AgentResult<T> resolved = deps.resultResolver().resolve(stored, contract);
        DefaultAgentRun<T> restored = DefaultAgentRun.restoredTerminal(
                stored, contract, resolved, deps.liveEventChannel(), deps.streamEpoch(), deps.clock());
        restored.commandPort(runCommandPort);
        return restored;
    }

    /** Lists durable runs belonging to this session in deterministic creation order. */
    public List<StoredRun> listRuns() {
        return deps.runStore().listRuns(key);
    }

    /** Returns the currently open or ready suspension batch for {@code runId}, if any. */
    public Optional<SuspensionBatch> openSuspension(String runId) {
        Objects.requireNonNull(runId, "runId");
        return deps.suspensionStore().findOpen(RunKey.of(key, runId));
    }

    /**
     * Submits a validated user answer or approval decision against a unified suspension batch.
     *
     * <p>When the final item settles, {@link SuspensionService} triggers the runtime resume
     * callback to claim and advance the run through {@link RunEngine}.
     */
    public SuspensionSubmitResult submitSuspension(
            String runId, String batchId, SuspensionSubmission submission) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(batchId, "batchId");
        Objects.requireNonNull(submission, "submission");
        return deps.suspensionService().submit(RunKey.of(key, runId), batchId, submission);
    }

    /**
     * Requests durable cancellation for {@code runId} in this session and signals any locally
     * executing run handle so in-flight model or tool calls unwind cooperatively.
     *
     * @param runId run identifier belonging to this session
     * @param request durable cancellation request whose run key must match this session and run
     * @return authoritative cancellation result reported by the store
     */
    public CancelResult cancel(String runId, CancelRequest request) {
        if (runId == null || runId.isBlank()) {
            throw JaException.invalidArgument("runId cannot be blank");
        }
        Objects.requireNonNull(request, "request");
        RunKey expectedKey = RunKey.of(key, runId);
        if (!expectedKey.equals(request.runKey())) {
            throw JaException.invalidArgument(
                    "CancelRequest runKey must match session '" + sessionId()
                            + "' and run '" + runId + "'");
        }
        String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(
                normalizeAbortReason(request.reason()), MAX_DIAGNOSTIC_CHARS);
        CancelRequest sanitized = new CancelRequest(
                expectedKey, request.operationKey(), request.actor(), safeReason);
        CancelResult result = deps.runStore().requestCancel(sanitized);
        if (result.terminal() || result.state() == RunState.SUSPENDED) {
            deps.cancelScheduledDeadlines().accept(expectedKey);
        }
        if (!result.terminal()) {
            cancelLocallyActiveRun(expectedKey, safeReason);
        }
        return result;
    }

    /**
     * Requests durable and cooperative cancellation for a child run owned by {@code parentRunId}
     * inside this session.
     *
     * @param parentRunId parent run identifier belonging to this session
     * @param childRunId target child run identifier matching {@code request.runKey().runId()}
     * @param request durable cancellation request targeting the child run
     * @return authoritative cancellation result reported by the execution store
     */
    public CancelResult cancelChild(String parentRunId, String childRunId, CancelRequest request) {
        if (parentRunId == null || parentRunId.isBlank()) {
            throw JaException.invalidArgument("parentRunId cannot be blank");
        }
        if (childRunId == null || childRunId.isBlank()) {
            throw JaException.invalidArgument("childRunId cannot be blank");
        }
        Objects.requireNonNull(request, "request");
        if (!childRunId.equals(request.runKey().runId())) {
            throw JaException.invalidArgument(
                    "CancelRequest runKey must match childRunId '" + childRunId + "'");
        }
        return deps.subRunExecutor().cancelChild(RunKey.of(key, parentRunId), request);
    }

    /**
     * Applies an audited operator disposition to an {@code OUTCOME_UNKNOWN} tool intent and
     * commits the transition atomically through {@link RunExecutionStore#commit(RunCommit)}.
     */
    public CommitResult resolveUnknownOutcome(OutcomeResolutionRequest request) {
        Objects.requireNonNull(request, "request");
        if (!key.equals(request.run().sessionKey())) {
            throw JaException.invalidArgument(
                    "OutcomeResolutionRequest run does not belong to session " + sessionId());
        }
        RunKey runKey = request.run();
        StoredRun stored = deps.runStore().findRun(runKey)
                .orElseThrow(() -> JaException.invalidArgument("Unknown run: " + runKey.runId()));
        Optional<RunCheckpoint> checkpointOpt = deps.runStore().findCheckpoint(runKey);
        List<ToolIntent> intents = deps.runStore().findIntents(runKey, request.batchId());
        Optional<ToolIntent> targetOpt = findIntentOptional(intents, request.callIndex());
        Instant now = deps.clock().instant();
        if (stored.state() != RunState.OUTCOME_UNKNOWN
                || checkpointOpt.isEmpty()
                || targetOpt.isEmpty()
                || targetOpt.get().state() != ToolIntentState.OUTCOME_UNKNOWN) {
            // Strictly read-only replay lookup so invalid probes never mutate durable state.
            Optional<CommitResult> replay = tryReplayResolution(
                    stored, checkpointOpt.orElse(null), request);
            if (replay.isPresent()) {
                reconcileReplayedResolutionDispatch(replay.get().run(), request.reason());
                return replay.get();
            }
            if (stored.state() != RunState.OUTCOME_UNKNOWN) {
                throw JaException.runOutcomeUnknown(
                        "Run '" + runKey.runId() + "' is in state " + stored.state()
                                + ", expected OUTCOME_UNKNOWN");
            }
            if (checkpointOpt.isEmpty()) {
                throw JaException.runOutcomeUnknown(
                        "Missing checkpoint for OUTCOME_UNKNOWN run: " + runKey.runId());
            }
            ToolIntent target = targetOpt.orElseThrow(() -> JaException.invalidArgument(
                    "Tool intent not found for batch '" + request.batchId()
                            + "' at callIndex " + request.callIndex()));
            throw JaException.runOutcomeUnknown(
                    "Tool intent '" + target.intentId() + "' is in state " + target.state()
                            + ", expected OUTCOME_UNKNOWN");
        }
        RunCheckpoint checkpoint = checkpointOpt.get();
        ToolIntent target = targetOpt.get();

        ExecutionFence effectiveFence = resolveFenceForResolution(stored, target, now);
        ToolIntent updatedIntent = buildResolvedIntent(target, request, effectiveFence, now);
        List<ToolIntent> updatedBatchIntents = new ArrayList<>(intents.size());
        for (ToolIntent existing : intents) {
            updatedBatchIntents.add(
                    existing.callIndex() == target.callIndex() ? updatedIntent : existing);
        }
        RunTransitionRules.OutcomeResolutionPlan plan = RunTransitionRules.planOutcomeResolution(
                stored, updatedBatchIntents, request.disposition());
        boolean remainingUnknown = plan.targetState() == RunState.OUTCOME_UNKNOWN;
        if (!remainingUnknown
                && stored.isCancelRequested()
                && request.disposition() == OutcomeDisposition.AUTHORIZE_RETRY) {
            throw JaException.cancelled(
                    "Cannot AUTHORIZE_RETRY for tool intent '" + target.intentId()
                            + "' because cancellation has been requested for run '"
                            + runKey.runId() + "'");
        }
        RunState targetState = plan.targetState();
        if (!remainingUnknown && !targetState.isTerminal()) {
            // Operator resolution is a new authorization boundary, not a way to bypass a
            // profile/model/tool/MCP revocation while the run was parked.
            RecoveryValidationResult authorization = deps.recoveryValidator()
                    .validateActiveAuthorization(stored, checkpoint.profile(), checkpoint);
            if (authorization instanceof RecoveryValidationResult.Rejected rejected) {
                throw recoveryRejectionException(runKey, rejected);
            }
        }
        ExecutionPhase nextPhase = remainingUnknown ? checkpoint.phase() : plan.nextPhase();
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                checkpoint.key(),
                Math.addExact(stored.revision(), 1L),
                nextPhase,
                checkpoint.turnIndex(),
                checkpoint.expectedTipEntryId(),
                checkpoint.assistantEntryId(),
                checkpoint.batchId(),
                checkpoint.profile(),
                checkpoint.turn(),
                checkpoint.accounting(),
                checkpoint.output(),
                checkpoint.queues());
        String sanitizedReason = SensitiveDataSanitizer.sanitizeDiagnostic(
                request.reason(), MAX_DIAGNOSTIC_CHARS);
        JournalEventDraft resolutionDraft = new JournalEventDraft(
                "tool.outcome_resolved",
                checkpoint.expectedTipEntryId(),
                JsonObject.builder()
                        .put("batchId", request.batchId())
                        .put("callIndex", request.callIndex())
                        .put("toolCallId", target.toolCallId())
                        .put("disposition", request.disposition().name())
                        .put("actor", request.actor())
                        .put("reason", sanitizedReason)
                        .build());
        List<JournalEventDraft> drafts;
        if (targetState.isTerminal()) {
            String errorCode = targetState == RunState.CANCELLED
                    ? JaErrorCode.CANCELLED.code()
                    : JaErrorCode.RUN_OUTCOME_UNKNOWN.code();
            drafts = List.of(
                    resolutionDraft,
                    RunTransitionRules.terminalMilestoneDraft(
                            targetState,
                            errorCode,
                            sanitizedReason,
                            sanitizedReason,
                            request.actor(),
                            request.operationKey()));
        } else {
            drafts = List.of(resolutionDraft);
        }
        RunCommit.ResolveUnknownOutcome commit = new RunCommit.ResolveUnknownOutcome(
                runKey,
                request.expectedRevision(),
                checkpoint.expectedTipEntryId(),
                effectiveFence,
                request,
                updatedIntent,
                targetState,
                nextPhase,
                nextCheckpoint,
                drafts);
        CommitResult result;
        try {
            result = deps.runStore().commit(commit);
        } catch (RuntimeException commitError) {
            if (commitError instanceof SessionConflictException
                    || commitError instanceof SessionNotFoundException) {
                throw commitError;
            }
            Optional<CommitResult> reconciled =
                    tryReconcileAmbiguousResolutionCommit(runKey, request);
            if (reconciled.isPresent()) {
                reconcileReplayedResolutionDispatch(reconciled.get().run(), request.reason());
                return reconciled.get();
            }
            throw commitError;
        }
        if (!result.idempotentReplay()) {
            // Emit before resuming or completing the parked handle so observers receive the
            // resolution strictly before RunResumed or terminal RunFailed.
            String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(
                    request.reason(), MAX_DIAGNOSTIC_CHARS);
            String eventReason = safeReason == null || safeReason.isBlank()
                    ? request.disposition().name()
                    : safeReason;
            Long resolvedCursor = null;
            for (JournalEvent appended : result.appendedEvents()) {
                if ("tool.outcome_resolved".equals(appended.eventType())) {
                    resolvedCursor = appended.cursor();
                }
            }
            publishRunEvent(
                    runKey,
                    new AgentEvent.ToolOutcomeResolved(
                            runKey,
                            request.batchId(),
                            request.callIndex(),
                            target.toolCallId(),
                            request.disposition(),
                            request.actor(),
                            eventReason),
                    resolvedCursor);
            if (result.run().state() == RunState.RUNNING
                    || result.run().state() == RunState.CANCEL_REQUESTED) {
                dispatchResolvedRun(result.run());
            } else if (result.run().state().isTerminal()) {
                completeAndEvictParkedRun(result.run(), request.reason(), result.appendedEvents());
            }
        } else {
            reconcileReplayedResolutionDispatch(result.run(), request.reason());
        }
        return result;
    }

    /** Manually compacts an idle session, returning the committed boundary payload when applied. */
    public Optional<CompactionPayload> compact() {
        CompactionOutcome outcome = compact(CompactionRequest.manual());
        return outcome.isApplied() ? Optional.of(outcome.payload()) : Optional.empty();
    }

    /**
     * Manually compacts an idle session under a scoped {@link SessionLifecycle.SessionPermit} and
     * a durable entryless {@code StartRunCommand} reservation.
     *
     * <p>Reserving durable ownership before calling {@link CompactionStrategy#compact} guarantees
     * cross-node exclusivity, lease heartbeats, truthful crash recovery ({@code FAILED/C0409} with
     * {@code unknownUsagePresent=true}), and exact replay outcomes without re-invoking providers.
     */
    public CompactionOutcome compact(CompactionRequest request) {
        Objects.requireNonNull(request, "request");
        try {
            try (SessionLifecycle.SessionPermit permit =
                    lifecycle.acquire(SessionLifecycle.Operation.COMPACT)) {
                AtomicBoolean compactShutdown = new AtomicBoolean();
                synchronized (stateLock) {
                    if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                        compactShutdown.set(true);
                    } else {
                        activeCompactShutdowns.add(compactShutdown);
                    }
                }
                try {
                    return compactWithPermit(request, permit, compactShutdown);
                } finally {
                    synchronized (stateLock) {
                        activeCompactShutdowns.remove(compactShutdown);
                    }
                }
            }
        } finally {
            drainPendingSignalsAfterPermitRelease();
        }
    }

    /** Executes manual compaction under an acquired session permit and runtime admission barrier. */
    private CompactionOutcome compactWithPermit(
            CompactionRequest request,
            SessionLifecycle.SessionPermit permit,
            AtomicBoolean compactShutdown) {
        reconcileLocalHandles();
        ensureNoOpenSuspension();
        String callerOperationKey = request.operationKey() != null
                ? OperationKeys.requireValidOperationKey(request.operationKey())
                : null;
        String fingerprint = compactionRequestFingerprint(request);
        ResolvedRunProfile operationProfile = activeOrDefaultResolvedProfile();
        RunProfile profile = operationProfile.definition();
        RunProfileSnapshot profileSnapshot = operationProfile.snapshot();
        ContextPolicy effectiveContextPolicy = operationProfile.effectiveContextPolicy();
        long startNanos = System.nanoTime();
        Instant operationStartedAt = deps.clock().instant();
        RunBudget budget = profileSnapshot.budget();
        Instant absoluteDeadline = computeAbsoluteDeadline(budget, operationStartedAt);
        BudgetTracker budgetTracker = new BudgetTracker(
                budget,
                RunAccounting.ZERO,
                deps.costEstimator(),
                deps.clock(),
                operationStartedAt);
        if (callerOperationKey != null) {
            Optional<StoredOperation> existingOpOpt =
                    deps.runStore().findOperation(key, callerOperationKey);
            if (existingOpOpt.isPresent()) {
                StoredOperation bound = existingOpOpt.get();
                if (!bound.requestFingerprint().equals(fingerprint)) {
                    throw new SessionConflictException(
                            key.sessionId(),
                            "Compaction operation key '" + callerOperationKey
                                    + "' was already bound with a different request fingerprint");
                }
                StoredRun existingRun = deps.runStore()
                        .findRun(RunKey.of(key, bound.runId()))
                        .orElseThrow(() -> JaException.runAdmissionOutcomeUnknown(
                                "Compaction operation key '" + callerOperationKey
                                        + "' is bound to missing run '" + bound.runId() + "'",
                                null));
                return resolveReplayedManualCompaction(
                        existingRun, callerOperationKey, absoluteDeadline, permit.cancellation());
            }
        }
        checkCompactionDeadline(absoluteDeadline, deps.clock().instant());

        deps.beginAdmission().run();
        boolean admissionReleased = false;
        ExecutionAdmissionController.AdmissionPermit runPermit = null;
        try {
            if (!deps.acceptsNewWork().getAsBoolean()) {
                throw JaException.executionRejected(
                        "Agent runtime is not accepting new compactions (draining or closing)");
            }
            Duration remainingForAdmission =
                    remainingDuration(absoluteDeadline, deps.clock().instant());
            if (remainingForAdmission != null
                    && (remainingForAdmission.isZero() || remainingForAdmission.isNegative())) {
                throw JaException.budgetExceeded("Manual compaction exceeded budget deadline");
            }
            runPermit = deps.admissionController().acquireRun(
                    key.tenantId(), permit.cancellation(), remainingForAdmission);
            if (!deps.acceptsNewWork().getAsBoolean()) {
                throw JaException.executionRejected(
                        "Agent runtime is not accepting new compactions (draining or closing)");
            }
            SessionReadView readView = deps.sessionStore().readActive(key);
            SessionTree tree = deps.sessionStore().readTree(key);
            SessionSnapshot expectedSnapshot = readView.session();
            String systemPrompt = effectiveSystemPrompt(profile);
            List<PromptSection> promptSections = resolvePromptSections(profile);
            List<ToolDefinition> tools = deps.toolCatalogSupplier().get().tools().stream()
                    .filter(profileSnapshot::permits)
                    .map(AgentTool::definition)
                    .toList();
            ContextUsage usage = contextManager.measure(
                    readView,
                    effectiveContextPolicy,
                    profileSnapshot.defaultModel(),
                    systemPrompt,
                    promptSections,
                    tools,
                    0L,
                    null);
            long fixedRequestTokens = contextManager.fixedRequestTokens(
                    systemPrompt,
                    promptSections,
                    tools,
                    0L);
            Instant nowBeforeReserve = deps.clock().instant();
            checkCompactionDeadline(absoluteDeadline, nowBeforeReserve);
            if (!deps.acceptsNewWork().getAsBoolean()) {
                throw JaException.executionRejected(
                        "Agent runtime is not accepting new compactions (draining or closing)");
            }
            String compactionRunId = UUID.randomUUID().toString();
            RunKey compactionRunKey = RunKey.of(key, compactionRunId);
            String operationKey = callerOperationKey != null
                    ? callerOperationKey
                    : COMPACT_OPERATION_PREFIX + compactionRunId;
            ExecutionFence initialFence = new ExecutionFence(
                    deps.instanceId(), 0L, nowBeforeReserve.plus(deps.leaseDuration()));
            RunAccounting initialAccounting = RunAccounting.ZERO.withUnknownUsage();
            JsonObject inProgressMetadata = encodeManualCompactionMetadata(
                    request.trigger(), "IN_PROGRESS", null, false);
            StoredRun startRun = new StoredRun(
                    compactionRunKey,
                    RunState.RUNNING,
                    ExecutionPhase.FINALIZE_RUN,
                    0L,
                    initialFence,
                    null,
                    null,
                    profileSnapshot,
                    initialAccounting,
                    null,
                    null,
                    null,
                    null,
                    0,
                    JaErrorCode.RUN_ADMISSION_OUTCOME_UNKNOWN.code(),
                    "Manual compaction interrupted before completion; outcome and usage unknown",
                    inProgressMetadata,
                    nowBeforeReserve,
                    nowBeforeReserve,
                    null);
            RunCheckpoint startCheckpoint = new RunCheckpoint(
                    compactionRunKey,
                    0L,
                    ExecutionPhase.FINALIZE_RUN,
                    0,
                    expectedSnapshot.tipEntryId(),
                    null,
                    null,
                    profileSnapshot,
                    TurnSnapshot.initial(0),
                    initialAccounting,
                    OutputProgress.none(),
                    PendingQueues.empty());
            JsonObject startedPayload = JsonObject.builder()
                    .put("trigger", request.trigger().name())
                    .put("status", "IN_PROGRESS")
                    .build();
            CommitResult started = deps.runStore().start(new StartRunCommand(
                    key,
                    expectedSnapshot.version(),
                    expectedSnapshot.tipEntryId(),
                    EntryBatch.of(List.of()),
                    startRun,
                    startCheckpoint,
                    operationKey,
                    fingerprint,
                    initialFence,
                    List.of(new JournalEventDraft(
                            "context.compaction_started",
                            null,
                            startedPayload))));
            admissionReleased = true;
            deps.endAdmission().run();
            if (started.idempotentReplay()) {
                runPermit.close();
                runPermit = null;
                return resolveReplayedManualCompaction(
                        started.run(), callerOperationKey, absoluteDeadline, permit.cancellation());
            }
            Instant nowAfterReserve = deps.clock().instant();
            if (started.run().fence() == null || started.run().fence().isExpiredAt(nowAfterReserve)) {
                throw JaException.runAdmissionOutcomeUnknown(
                        "Manual compaction reservation lease expired before summary invocation",
                        null);
            }
            Duration remainingForProvider = remainingDuration(absoluteDeadline, nowAfterReserve);
            if (remainingForProvider != null
                    && (remainingForProvider.isZero() || remainingForProvider.isNegative())) {
                Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
                JaException budgetError = JaException.budgetExceeded(
                        "Manual compaction exceeded budget deadline");
                finishManualCompactionSuppressingSecondary(
                        started,
                        startCheckpoint,
                        request,
                        null,
                        CompactionOutcome.failed(
                                "Manual compaction exceeded budget deadline",
                                Usage.ZERO,
                                elapsed),
                        RunAccounting.ZERO,
                        true,
                        started.run().fence(),
                        budgetError);
                throw budgetError;
            }
            if (isCompactShutdownTriggered(compactShutdown)) {
                throw compactionShutdownOutcomeUnknown(null);
            }
            AtomicBoolean deadlineFired = new AtomicBoolean();
            int modelCallsBefore = budgetTracker.snapshot(Duration.ZERO).modelCalls();
            try (CancellationTokenSource compactionCancel = new CancellationTokenSource();
                    SegmentLease lease = SegmentLease.create(
                            deps.runStore(),
                            started.run().key(),
                            started.run().fence(),
                            deps.leaseDuration(),
                            deps.clock(),
                            () -> compactionCancel.cancel("Manual compaction lease lost"),
                            intent -> compactionCancel.cancel(normalizeAbortReason(intent.reason())),
                            deps.operationalMetrics())) {
                if (!lease.startEnsuringFreshLease()) {
                    throw JaException.runAdmissionOutcomeUnknown(
                            "Manual compaction lease could not be confirmed before summary invocation",
                            null);
                }
                remainingForProvider = remainingDuration(absoluteDeadline, deps.clock().instant());
                if (remainingForProvider != null
                        && (remainingForProvider.isZero() || remainingForProvider.isNegative())) {
                    Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
                    JaException budgetError = JaException.budgetExceeded(
                            "Manual compaction exceeded budget deadline");
                    finishManualCompactionSuppressingSecondary(
                            started,
                            startCheckpoint,
                            request,
                            null,
                            CompactionOutcome.failed(
                                    "Manual compaction exceeded budget deadline",
                                    Usage.ZERO,
                                    elapsed),
                            RunAccounting.ZERO,
                            true,
                            lease.currentFence(),
                            budgetError);
                    throw budgetError;
                }
                AutoCloseable parentLink = permit.cancellation().onCancel(
                        () -> compactionCancel.cancel(permit.cancellation().reason()));
                ScheduledFuture<?> deadlineTimer = scheduleCompactionDeadline(
                        remainingForProvider, deadlineFired, compactionCancel);
                CompactionOutcome outcome;
                budgetTracker.attachOwnershipGuard(() -> {
                    if (lease.isFenceLost()
                            || lease.currentFence().isExpiredAt(deps.clock().instant())) {
                        compactionCancel.cancel("Manual compaction lease lost or expired");
                        throw new SessionConflictException(
                                sessionId(),
                                "Manual compaction lease lost or expired for run "
                                        + started.run().runId());
                    }
                });
                try {
                    outcome = deps.compactionStrategy().compact(
                            tree,
                            effectiveContextPolicy,
                            request,
                            fixedRequestTokens,
                            usage.effectiveInputTokens(),
                            usage.source(),
                            budgetTracker,
                            absoluteDeadline,
                            deps.ttftTimeout(),
                            compactionCancel);
                } catch (SessionConflictException conflict) {
                    if (isCompactShutdownTriggered(compactShutdown)) {
                        throw compactionShutdownOutcomeUnknown(conflict);
                    }
                    throw JaException.runAdmissionOutcomeUnknown(
                            "Manual compaction lease expired before completion; reconcile before retrying",
                            conflict);
                } catch (JaException error) {
                    if (isCompactShutdownTriggered(compactShutdown)) {
                        throw compactionShutdownOutcomeUnknown(error);
                    }
                    if (lease.isFenceLost()
                            || lease.currentFence().isExpiredAt(deps.clock().instant())) {
                        throw JaException.runAdmissionOutcomeUnknown(
                                "Manual compaction lease lost or expired before completion; reconcile before retrying",
                                error);
                    }
                    Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
                    RunAccounting accounting = snapshotCompactionAccounting(
                            budgetTracker, elapsed, modelCallsBefore, deadlineFired.get());
                    if (deadlineFired.get()) {
                        JaException budgetError = JaException.of(
                                JaErrorCode.BUDGET_EXCEEDED,
                                false,
                                null,
                                null,
                                "Manual compaction exceeded budget deadline",
                                error);
                        finishManualCompactionSuppressingSecondary(
                                started,
                                startCheckpoint,
                                request,
                                null,
                                CompactionOutcome.failed(
                                        "Manual compaction exceeded budget deadline",
                                        Usage.ZERO,
                                        elapsed),
                                accounting,
                                true,
                                lease.currentFence(),
                                budgetError);
                        throw budgetError;
                    }
                    CompactionOutcome failureOutcome = error.errorCode() == JaErrorCode.CANCELLED
                            ? CompactionOutcome.cancelled(extractMessage(error), Usage.ZERO, elapsed)
                            : CompactionOutcome.failed(extractMessage(error), Usage.ZERO, elapsed);
                    finishManualCompactionSuppressingSecondary(
                            started,
                            startCheckpoint,
                            request,
                            null,
                            failureOutcome,
                            accounting,
                            false,
                            lease.currentFence(),
                            error);
                    throw error;
                } catch (RuntimeException error) {
                    if (isCompactShutdownTriggered(compactShutdown)) {
                        throw compactionShutdownOutcomeUnknown(error);
                    }
                    if (lease.isFenceLost()
                            || lease.currentFence().isExpiredAt(deps.clock().instant())) {
                        throw JaException.runAdmissionOutcomeUnknown(
                                "Manual compaction lease lost or expired before completion; reconcile before retrying",
                                error);
                    }
                    Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
                    RunAccounting accounting = snapshotCompactionAccounting(
                            budgetTracker, elapsed, modelCallsBefore, deadlineFired.get());
                    if (deadlineFired.get()) {
                        JaException budgetError = JaException.of(
                                JaErrorCode.BUDGET_EXCEEDED,
                                false,
                                null,
                                null,
                                "Manual compaction exceeded budget deadline",
                                error);
                        finishManualCompactionSuppressingSecondary(
                                started,
                                startCheckpoint,
                                request,
                                null,
                                CompactionOutcome.failed(
                                        "Manual compaction exceeded budget deadline",
                                        Usage.ZERO,
                                        elapsed),
                                accounting,
                                true,
                                lease.currentFence(),
                                budgetError);
                        throw budgetError;
                    }
                    CompactionOutcome failureOutcome = compactionCancel.isCancelled()
                            ? CompactionOutcome.cancelled(extractMessage(error), Usage.ZERO, elapsed)
                            : CompactionOutcome.failed(extractMessage(error), Usage.ZERO, elapsed);
                    finishManualCompactionSuppressingSecondary(
                            started,
                            startCheckpoint,
                            request,
                            null,
                            failureOutcome,
                            accounting,
                            false,
                            lease.currentFence(),
                            error);
                    throw error;
                } finally {
                    budgetTracker.attachOwnershipGuard(null);
                    if (deadlineTimer != null) {
                        deadlineTimer.cancel(false);
                    }
                    try {
                        parentLink.close();
                    } catch (Exception ignored) {
                        LOGGER.debug("Failed to close compaction cancellation link", ignored);
                    }
                }
                Duration elapsed = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
                // Only record summary usage when the strategy did not already settle against the tracker.
                if (budgetTracker.snapshot(elapsed).modelCalls() == modelCallsBefore
                        && outcome.summaryUsage() != null
                        && outcome.summaryUsage().totalTokens() > 0) {
                    budgetTracker.recordCompactionUsage(
                            profileSnapshot.defaultModel(), outcome.summaryUsage());
                }
                RunAccounting accounting = snapshotCompactionAccounting(
                        budgetTracker, elapsed, modelCallsBefore, deadlineFired.get());
                if (isCompactShutdownTriggered(compactShutdown)
                        && (outcome.status() == CompactionStatus.CANCELLED
                                || permit.cancellation().isCancelled()
                                || compactionCancel.isCancelled())) {
                    throw compactionShutdownOutcomeUnknown(null);
                }
                if (lease.isFenceLost()
                        || lease.currentFence().isExpiredAt(deps.clock().instant())) {
                    if (isCompactShutdownTriggered(compactShutdown)) {
                        throw compactionShutdownOutcomeUnknown(null);
                    }
                    throw JaException.runAdmissionOutcomeUnknown(
                            "Manual compaction lease lost or expired before completion; reconcile before retrying",
                            null);
                }
                if (deadlineFired.get()) {
                    JaException budgetError = JaException.budgetExceeded(
                            "Manual compaction exceeded budget deadline");
                    finishManualCompactionSuppressingSecondary(
                            started,
                            startCheckpoint,
                            request,
                            null,
                            CompactionOutcome.failed(
                                    "Manual compaction exceeded budget deadline",
                                    Usage.ZERO,
                                    elapsed),
                            accounting,
                            true,
                            lease.currentFence(),
                            budgetError);
                    throw budgetError;
                }
                if (!outcome.isApplied()) {
                    try {
                        finishManualCompactionAttempt(
                                started,
                                startCheckpoint,
                                request,
                                null,
                                outcome,
                                accounting,
                                false,
                                lease.currentFence());
                    } catch (SessionConflictException conflict) {
                        throw JaException.runAdmissionOutcomeUnknown(
                                "Manual compaction lease lost before finalization commit; reconcile before retrying",
                                conflict);
                    }
                    return outcome;
                }
                if (permit.cancellation().isCancelled()) {
                    if (isCompactShutdownTriggered(compactShutdown)) {
                        throw compactionShutdownOutcomeUnknown(null);
                    }
                    String reason = normalizeAbortReason(permit.cancellation().reason());
                    JaException cancelled = JaException.cancelled(reason);
                    finishManualCompactionSuppressingSecondary(
                            started,
                            startCheckpoint,
                            request,
                            null,
                            CompactionOutcome.cancelled(reason, Usage.ZERO, elapsed),
                            accounting,
                            false,
                            lease.currentFence(),
                            cancelled);
                    throw cancelled;
                }
                try {
                    finishManualCompactionAttempt(
                            started,
                            startCheckpoint,
                            request,
                            outcome.payload(),
                            outcome,
                            accounting,
                            false,
                            lease.currentFence());
                } catch (SessionConflictException conflict) {
                    throw JaException.runAdmissionOutcomeUnknown(
                            "Manual compaction lease lost before finalization commit; reconcile before retrying",
                            conflict);
                }
                contextManager.invalidateAnchor();
                return outcome;
            }
        } finally {
            if (!admissionReleased) {
                deps.endAdmission().run();
            }
            if (runPermit != null) {
                runPermit.close();
            }
        }
    }

    /** Switches this session's active tip to an existing entry without copying history. */
    public SessionSnapshot branch(String targetEntryId) {
        Objects.requireNonNull(targetEntryId, "targetEntryId");
        try {
            try (SessionLifecycle.SessionPermit ignored =
                    lifecycle.acquire(SessionLifecycle.Operation.COMPACT)) {
                ensureNoOpenSuspension();
                SessionSnapshot current = snapshot();
                SessionSnapshot updated = deps.sessionStore().branch(key, current.version(), targetEntryId);
                contextManager.invalidateAnchor();
                return updated;
            }
        } finally {
            drainPendingSignalsAfterPermitRelease();
        }
    }

    /** Reads the session header and active path back to its effective compaction boundary. */
    public SessionReadView readActive() {
        return deps.sessionStore().readActive(key);
    }

    /** Reads the complete session tree including inactive branches for inspection or maintenance. */
    public SessionTree readTree() {
        return deps.sessionStore().readTree(key);
    }

    /**
     * Measures the active path's token usage against the configured context policy using the
     * runtime's default profile, effective system prompt, and merged prompt sections so callers
     * stay calibrated with the engine's planner instead of duplicating token estimation.
     */
    public ContextUsage contextUsage() {
        SessionReadView readView = deps.sessionStore().readActive(key);
        ResolvedRunProfile operationProfile = activeOrDefaultResolvedProfile();
        RunProfile profile = operationProfile.definition();
        RunProfileSnapshot snapshot = operationProfile.snapshot();
        List<ToolDefinition> tools = deps.toolCatalogSupplier().get().tools().stream()
                .filter(snapshot::permits)
                .map(AgentTool::definition)
                .toList();
        return contextManager.measure(
                readView,
                operationProfile.effectiveContextPolicy(),
                snapshot.defaultModel(),
                effectiveSystemPrompt(profile),
                resolvePromptSections(profile),
                tools,
                0L,
                null);
    }

    /** Enqueues one inner-loop steering message; rejected while a suspension owns the session. */
    public void steer(UserMessage message) {
        Objects.requireNonNull(message, "message");
        validateAndDecodeAttachments(List.of(message), sessionOperationModel());
        if (lifecycle.isClosing() || lifecycle.isClosed()) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
        reconcileLocalHandles();
        ensureNoOpenSuspension();
        synchronized (stateLock) {
            if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                throw JaException.invalidArgument("Session is closed: " + sessionId());
            }
            if (acceptsRunCommandsLocked(activeRun)) {
                steeringQueue.enqueue(message);
            } else if (activeRun != null
                    || !suspendedRunsById.isEmpty()
                    || !reconcilableRunsById.isEmpty()) {
                deferredSteeringQueue.enqueue(message);
            } else {
                transferQueueLocked(
                        deferredSteeringQueue::peek,
                        steeringQueue::enqueue,
                        () -> deferredSteeringQueue.drain(QueueDrainMode.ONE_AT_A_TIME));
                if (deferredSteeringQueue.size() > 0) {
                    deferredSteeringQueue.enqueue(message);
                } else {
                    steeringQueue.enqueue(message);
                }
            }
        }
    }

    /** Enqueues one outer-loop follow-up message; rejected while a suspension owns the session. */
    public void followUp(UserMessage message) {
        Objects.requireNonNull(message, "message");
        validateAndDecodeAttachments(List.of(message), sessionOperationModel());
        if (lifecycle.isClosing() || lifecycle.isClosed()) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
        reconcileLocalHandles();
        ensureNoOpenSuspension();
        synchronized (stateLock) {
            if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                throw JaException.invalidArgument("Session is closed: " + sessionId());
            }
            if (acceptsRunCommandsLocked(activeRun)) {
                followUpQueue.enqueue(message);
            } else if (activeRun != null
                    || !suspendedRunsById.isEmpty()
                    || !reconcilableRunsById.isEmpty()) {
                deferredFollowUpQueue.enqueue(message);
            } else {
                transferQueueLocked(
                        deferredFollowUpQueue::peek,
                        followUpQueue::enqueue,
                        () -> deferredFollowUpQueue.drain(QueueDrainMode.ONE_AT_A_TIME));
                if (deferredFollowUpQueue.size() > 0) {
                    deferredFollowUpQueue.enqueue(message);
                } else {
                    followUpQueue.enqueue(message);
                }
            }
        }
    }

    /** Enqueues one steering message for the named active run before its final drain closes. */
    public void steer(String runId, UserMessage message) {
        enqueueForRun(runId, message, true);
    }

    /** Enqueues one follow-up message for the named active run before its final drain closes. */
    public void followUp(String runId, UserMessage message) {
        enqueueForRun(runId, message, false);
    }

    /**
     * Validates and enqueues a run-scoped command under the final queue-selection lock.
     *
     * @param runId active target run identity
     * @param message command payload to enqueue
     * @param steering whether to enqueue into the inner-loop steering queue
     */
    private void enqueueForRun(String runId, UserMessage message, boolean steering) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(message, "message");
        validateAndDecodeAttachments(List.of(message), sessionOperationModel(runId));
        if (lifecycle.isClosing() || lifecycle.isClosed()) {
            throw new SessionConflictException(sessionId(), "Session is closed: " + sessionId());
        }
        reconcileLocalHandles();
        ensureNoOpenSuspension();
        synchronized (stateLock) {
            if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                throw new SessionConflictException(sessionId(), "Session is closed: " + sessionId());
            }
            if (activeRun == null
                    || !activeRun.runId().equals(runId)
                    || !acceptsRunCommandsLocked(activeRun)) {
                throw new SessionConflictException(
                        sessionId(),
                        "Run '" + runId + "' is no longer accepting steering or follow-up messages");
            }
            if (steering) {
                steeringQueue.enqueue(message);
            } else {
                followUpQueue.enqueue(message);
            }
        }
    }

    /**
     * Selects live commands for the active run and closes its acceptance window atomically if empty.
     *
     * @param runId active target run identity
     * @param steeringMode inner-loop drain policy
     * @param followUpMode outer-loop drain policy
     * @param allowFollowUp whether follow-up may be selected after steering
     * @param closeBoundaryIfEmpty whether an empty selection closes run-scoped command acceptance
     * @return selected pending messages by queue category
     */
    private PendingQueues drainPendingCommandsForRun(
            String runId,
            QueueDrainMode steeringMode,
            QueueDrainMode followUpMode,
            boolean allowFollowUp,
            boolean closeBoundaryIfEmpty) {
        synchronized (stateLock) {
            if (activeRun == null
                    || !activeRun.runId().equals(runId)
                    || !acceptsRunCommandsLocked(activeRun)) {
                return PendingQueues.empty();
            }
            List<UserMessage> steering = steeringQueue.drain(steeringMode);
            List<UserMessage> followUp = List.of();
            if (steering.isEmpty() && allowFollowUp) {
                followUp = followUpQueue.drain(followUpMode);
            }
            if (closeBoundaryIfEmpty && steering.isEmpty() && followUp.isEmpty()) {
                commandBoundaryClosedRunId = runId;
            }
            return new PendingQueues(steering, followUp);
        }
    }

    /**
     * Peeks leading live commands for the active run without releasing queue capacity, optionally
     * sealing an empty acceptance boundary until durable turn persistence succeeds.
     */
    private PendingQueues peekPendingCommandsForRun(
            String runId,
            QueueDrainMode steeringMode,
            QueueDrainMode followUpMode,
            boolean allowFollowUp,
            boolean closeBoundaryIfEmpty) {
        synchronized (stateLock) {
            if (activeRun == null
                    || !activeRun.runId().equals(runId)
                    || !acceptsRunCommandsLocked(activeRun)) {
                return PendingQueues.empty();
            }
            List<UserMessage> steering = steeringQueue.peek(steeringMode);
            List<UserMessage> followUp = List.of();
            if (steering.isEmpty() && allowFollowUp) {
                followUp = followUpQueue.peek(followUpMode);
            }
            if (closeBoundaryIfEmpty && steering.isEmpty() && followUp.isEmpty()) {
                commandBoundaryClosedRunId = runId;
            }
            return new PendingQueues(steering, followUp);
        }
    }

    /** Consumes previously peeked head messages after durable turn persistence succeeds. */
    private void confirmPendingCommandsConsumedForRun(
            String runId, int steeringCount, int followUpCount) {
        if (runId == null) {
            return;
        }
        synchronized (stateLock) {
            if (pendingCommandAck != null && pendingCommandAck.runId().equals(runId)) {
                pendingCommandAck = null;
            }
            if (!ownsCommandQueuesLocked(runId)) {
                return;
            }
            if (steeringCount > 0) {
                steeringQueue.consumeHead(steeringCount);
            }
            if (followUpCount > 0) {
                followUpQueue.consumeHead(followUpCount);
            }
        }
    }

    /** Reopens a closed command acceptance boundary when finalization fails without committing. */
    private void reopenPendingCommandBoundaryForRun(String runId) {
        if (runId == null) {
            return;
        }
        synchronized (stateLock) {
            if (runId.equals(commandBoundaryClosedRunId)) {
                commandBoundaryClosedRunId = null;
            }
        }
    }

    /** Records an unresolved ambiguous turn commit for reconciliation on next durable load. */
    private void deferPendingCommandAckForRun(
            String runId,
            long preCommitRevision,
            int steeringCount,
            int followUpCount,
            boolean closedBoundary) {
        if (runId == null || (!closedBoundary && steeringCount <= 0 && followUpCount <= 0)) {
            return;
        }
        synchronized (stateLock) {
            pendingCommandAck = new PendingCommandAck(
                    runId, preCommitRevision, steeringCount, followUpCount, closedBoundary);
        }
    }

    /** Reconciles any deferred ambiguous command acknowledgement against durable run revision. */
    private void reconcilePendingCommandAckForRun(
            String runId, long durableRevision, boolean terminal) {
        if (runId == null) {
            return;
        }
        synchronized (stateLock) {
            PendingCommandAck pending = pendingCommandAck;
            if (pending == null || !pending.runId().equals(runId)) {
                return;
            }
            pendingCommandAck = null;
            if (durableRevision > pending.preCommitRevision() || terminal) {
                if (ownsCommandQueuesLocked(runId)) {
                    if (pending.steeringCount() > 0) {
                        steeringQueue.consumeHead(pending.steeringCount());
                    }
                    if (pending.followUpCount() > 0) {
                        followUpQueue.consumeHead(pending.followUpCount());
                    }
                }
            } else if ((pending.closedBoundary() || runId.equals(commandBoundaryClosedRunId))
                    && runId.equals(commandBoundaryClosedRunId)) {
                commandBoundaryClosedRunId = null;
            }
        }
    }

    /**
     * Returns whether a handle still owns an open command-consumption boundary under {@code stateLock}.
     *
     * @param run active handle to check
     * @return whether new run-scoped commands can still be consumed
     */
    private boolean acceptsRunCommandsLocked(DefaultAgentRun<?> run) {
        return run != null
                && !run.state().isTerminal()
                && run.state() != RunState.CANCEL_REQUESTED
                && !run.runId().equals(commandBoundaryClosedRunId);
    }

    /** Spawns one isolated child run inheriting narrowed permissions from {@code parentRunId}. */
    public <T> ChildRunHandle<T> spawnChild(String parentRunId, ChildRunRequest<T> request) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        Objects.requireNonNull(request, "request");
        // Share the runtime admission barrier with startResolved so drain() rejects spawnChild
        // before any durable child session or run record is written.
        deps.beginAdmission().run();
        try {
            if (!deps.acceptsNewWork().getAsBoolean()) {
                throw JaException.executionRejected(
                        "Agent runtime is not accepting new child runs (draining or closing)");
            }
            RunKey parentKey = RunKey.of(key, parentRunId);
            StoredRun parent = deps.runStore().findRun(parentKey)
                    .orElseThrow(() -> JaException.invalidArgument("Unknown parent run: " + parentRunId));
            CancellationToken parentCancellation = liveCancellation(parentRunId);
            return deps.subRunExecutor().spawn(
                    parentKey, parent.profile(), parent.subrunDepth(), request, parentCancellation);
        } finally {
            deps.endAdmission().run();
        }
    }

    /** Waits up to {@code timeout} for child runs owned by {@code parentRunId}. */
    public ChildWaitResult waitForChildren(
            String parentRunId, List<RunKey> children, boolean requireAll, Duration timeout) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        Objects.requireNonNull(children, "children");
        RunKey parentKey = RunKey.of(key, parentRunId);
        CancellationToken parentCancellation = liveCancellation(parentRunId);
        return deps.subRunExecutor().waitForChildren(
                parentKey, children, requireAll, timeout, parentCancellation);
    }

    /**
     * Returns whether the session has no active run, no pinned suspended or unknown-outcome run,
     * no pending steering or follow-up queue messages, no active permit, and is still open.
     */
    public boolean isIdle() {
        synchronized (stateLock) {
            if (activeRun != null
                    || !suspendedRunsById.isEmpty()
                    || !reconcilableRunsById.isEmpty()
                    || steeringQueue.size() > 0
                    || followUpQueue.size() > 0
                    || deferredSteeringQueue.size() > 0
                    || deferredFollowUpQueue.size() > 0) {
                return false;
            }
        }
        return lifecycle.isIdle();
    }

    /**
     * Atomically verifies that this session has no active runs, observers, compactions, queued
     * commands, or active permits, and transitions it to closing so eviction cannot race with
     * concurrent {@code steer}, {@code followUp}, or run admission.
     */
    /**
     * Pins this open session facade against idle cache eviction during admitted-child handoff.
     *
     * @return {@code true} if pinned while still open, {@code false} if already closing or closed
     */
    boolean tryPinForAdmission() {
        synchronized (stateLock) {
            if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                return false;
            }
            evictionPins++;
            return true;
        }
    }

    /** Releases one admission pin previously acquired via {@link #tryPinForAdmission()}. */
    void unpinForAdmission() {
        synchronized (stateLock) {
            if (evictionPins > 0) {
                evictionPins--;
            }
        }
    }

    /** Atomically verifies idle state and transitions to closing for cache eviction. */
    boolean tryClaimIdleForEviction() {
        synchronized (stateLock) {
            if (closingOrClosed
                    || evictionPins > 0
                    || activeRun != null
                    || !suspendedRunsById.isEmpty()
                    || !reconcilableRunsById.isEmpty()
                    || !observersByRunId.isEmpty()
                    || !activeCompactShutdowns.isEmpty()
                    || !pendingSignals.isEmpty()
                    || steeringQueue.size() > 0
                    || followUpQueue.size() > 0
                    || deferredSteeringQueue.size() > 0
                    || deferredFollowUpQueue.size() > 0) {
                return false;
            }
            if (!lifecycle.tryBeginCloseIfIdle()) {
                return false;
            }
            closingOrClosed = true;
            return true;
        }
    }

    /** Returns the timestamp of the most recent lifecycle transition on this session. */
    public Instant lastActivityAt() {
        return lifecycle.lastActivityAt();
    }

    /** Cancels active local work and waits up to the configured runtime shutdown timeout. */
    @Override
    public void close() {
        close(deps.shutdownTimeout());
    }

    /** Cancels active local work and waits up to {@code timeout} before releasing session state. */
    public void close(Duration timeout) {
        closeForShutdown(timeout, "Session closed");
    }

    /**
     * Bounded shutdown path detaching suspended handles and cancelling only the local segment
     * token without issuing a durable business {@code requestCancel}, so peer runtime instances
     * or restarts can recover in-flight runs cleanly.
     */
    void closeForShutdown(Duration timeout, String abortReason) {
        closeInternal(timeout, abortReason, false);
    }

    /** Completes shutdown for a session already claimed closing by {@link #tryClaimIdleForEviction()}. */
    void finishEvictedClose() {
        closeInternal(deps.shutdownTimeout(), "Session evicted", true);
    }

    /** Shared bounded shutdown path; skips {@code tryBeginClose} only when eviction already claimed it. */
    private void closeInternal(Duration timeout, String abortReason, boolean alreadyClaimedClosing) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        long deadlineNanos = computeShutdownDeadlineNanos(timeout);
        if (!alreadyClaimedClosing && !lifecycle.tryBeginClose()) {
            return;
        }
        DefaultAgentRun<?> active;
        List<DefaultAgentRun<?>> suspended;
        List<DefaultAgentRun<?>> reconcilable;
        List<DefaultAgentRun<?>> observers = new ArrayList<>();
        synchronized (stateLock) {
            closingOrClosed = true;
            for (AtomicBoolean compactShutdown : activeCompactShutdowns) {
                compactShutdown.set(true);
            }
            active = activeRun;
            suspended = new ArrayList<>(suspendedRunsById.values());
            suspendedRunsById.clear();
            reconcilable = new ArrayList<>(reconcilableRunsById.values());
            reconcilableRunsById.clear();
            for (List<DefaultAgentRun<?>> list : observersByRunId.values()) {
                for (DefaultAgentRun<?> observer : list) {
                    if (!containsIdentity(observers, observer)) {
                        observers.add(observer);
                    }
                }
            }
            observersByRunId.clear();
        }
        try {
            // Mark shutdown BEFORE cancelling active permit tokens so RunEngine and post-advance
            // hooks distinguish graceful rolling shutdown from business cancellation.
            if (active != null) {
                active.markShutdownRequested();
            }
            for (DefaultAgentRun<?> run : suspended) {
                run.markShutdownRequested();
            }
            for (DefaultAgentRun<?> run : reconcilable) {
                run.markShutdownRequested();
            }
            for (DefaultAgentRun<?> run : observers) {
                run.markShutdownRequested();
            }
            lifecycle.cancelActive(abortReason);
            for (DefaultAgentRun<?> run : suspended) {
                if (run != active) {
                    run.detachForShutdown();
                }
            }
            for (DefaultAgentRun<?> run : reconcilable) {
                if (run != active) {
                    run.detachForShutdown();
                }
            }
            for (DefaultAgentRun<?> run : observers) {
                if (run != active) {
                    run.detachForShutdown();
                }
            }
            if (active != null) {
                // Cancel only local execution cooperatively; never invoke business abort/requestCancel.
                active.cancellationSource().cancel(abortReason);
                active.detachForShutdown();
            }
            lifecycle.awaitIdle(timeout);
        } finally {
            lifecycle.markClosed();
            synchronized (stateLock) {
                if (activeRun != null && activeRun != active) {
                    if (active == null) {
                        active = activeRun;
                    } else if (!containsIdentity(observers, activeRun)) {
                        observers.add(activeRun);
                    }
                }
                for (DefaultAgentRun<?> run : suspendedRunsById.values()) {
                    if (!containsIdentity(suspended, run)) {
                        suspended.add(run);
                    }
                }
                for (DefaultAgentRun<?> run : reconcilableRunsById.values()) {
                    if (!containsIdentity(reconcilable, run)) {
                        reconcilable.add(run);
                    }
                }
                for (List<DefaultAgentRun<?>> list : observersByRunId.values()) {
                    for (DefaultAgentRun<?> observer : list) {
                        if (!containsIdentity(observers, observer)) {
                            observers.add(observer);
                        }
                    }
                }
                activeRun = null;
                commandQueuesOwnerRunId = null;
                activePermit = null;
                activeSegment = null;
                suspendedRunsById.clear();
                reconcilableRunsById.clear();
                carriedCompactionAccounting.clear();
                latestPublishedSegmentByRunId.clear();
                pendingCommandAck = null;
                observersByRunId.clear();
                pendingSignals.clear();
                pendingAbortReasons.clear();
                terminalCache.clear();
            }
            settleUnresolvedHandlesForShutdown(active, suspended, reconcilable, observers);
            closeDetachedObservers(deadlineNanos, active, suspended, reconcilable, observers);
            deps.closeListener().accept(this);
        }
    }

    /** Creates the standard {@code C0409} error used when shutdown ends local observation. */
    private static JaException shutdownObservationError() {
        return JaException.runAdmissionOutcomeUnknown(
                "Runtime shut down while run remained non-terminal; recover or query durable state",
                null);
    }

    /**
     * Publishes a newly created run segment only if shutdown has not already started, preventing
     * late admission from binding a run handle to an already-cancelled lifecycle token.
     */
    private boolean tryPublishRunSegmentLocked(
            DefaultAgentRun<?> run,
            ExecutionSegment segment,
            SessionLifecycle.SessionPermit permit,
            boolean registerObserver) {
        if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
            return false;
        }
        activeRun = run;
        activateCommandQueuesLocked(run.runId());
        activePermit = permit;
        activeSegment = segment;
        latestPublishedSegmentByRunId.put(run.runId(), segment);
        RunAccounting carried = carriedCompactionAccounting.get(run.runId());
        if (carried != null) {
            segment.seedInitialAccounting(carried);
        }
        if (registerObserver) {
            registerObserverLocked(run);
        }
        return true;
    }

    /** Marks an unpublished run handle as shutdown-interrupted and settles observers with C0409. */
    private static void settleUnpublishedRunForShutdown(DefaultAgentRun<?> run) {
        run.markShutdownRequested();
        run.detachForShutdown();
        settleUnresolvedHandlesForShutdown(run, List.of(), List.of(), List.of());
        run.closeDetachedObservers(System.nanoTime());
    }

    /** Computes a monotonic shutdown deadline in nanoseconds without overflowing large durations. */
    private static long computeShutdownDeadlineNanos(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            return System.nanoTime();
        }
        long nanos;
        try {
            nanos = timeout.toNanos();
        } catch (ArithmeticException overflow) {
            nanos = Long.MAX_VALUE / 2L;
        }
        return System.nanoTime() + nanos;
    }

    /** Closes detached observer resources across all shutdown-settled handles within {@code deadlineNanos}. */
    private static void closeDetachedObservers(
            long deadlineNanos,
            DefaultAgentRun<?> active,
            List<DefaultAgentRun<?>> suspended,
            List<DefaultAgentRun<?>> reconcilable,
            List<DefaultAgentRun<?>> observers) {
        if (active != null) {
            active.closeDetachedObservers(deadlineNanos);
        }
        for (DefaultAgentRun<?> run : suspended) {
            run.closeDetachedObservers(deadlineNanos);
        }
        for (DefaultAgentRun<?> run : reconcilable) {
            run.closeDetachedObservers(deadlineNanos);
        }
        for (DefaultAgentRun<?> run : observers) {
            run.closeDetachedObservers(deadlineNanos);
        }
    }

    /** Closes both session and admission permits independently and replays deferred signals if held. */
    private void closePermitsSafely(
            SessionLifecycle.SessionPermit permit,
            ExecutionAdmissionController.AdmissionPermit runPermit) {
        try {
            if (permit != null) {
                permit.close();
            }
        } finally {
            try {
                if (runPermit != null) {
                    runPermit.close();
                }
            } finally {
                if (permit != null) {
                    drainPendingSignalsAfterPermitRelease();
                }
            }
        }
    }

    /**
     * Fails every remaining non-terminal local observer handle with {@code C0409} during shutdown
     * so public {@code result()} and child futures settle cleanly while durable rows remain intact.
     */
    private static void settleUnresolvedHandlesForShutdown(
            DefaultAgentRun<?> active,
            List<DefaultAgentRun<?>> suspended,
            List<DefaultAgentRun<?>> reconcilable,
            List<DefaultAgentRun<?>> observers) {
        JaException shutdownError = shutdownObservationError();
        List<DefaultAgentRun<?>> all = new ArrayList<>();
        if (active != null) {
            all.add(active);
        }
        for (DefaultAgentRun<?> run : suspended) {
            if (!containsIdentity(all, run)) {
                all.add(run);
            }
        }
        for (DefaultAgentRun<?> run : reconcilable) {
            if (!containsIdentity(all, run)) {
                all.add(run);
            }
        }
        for (DefaultAgentRun<?> run : observers) {
            if (!containsIdentity(all, run)) {
                all.add(run);
            }
        }
        for (DefaultAgentRun<?> run : all) {
            if (!run.state().isTerminal()) {
                run.failObservation(shutdownError);
            }
        }
    }

    /**
     * Resolves recovery contracts from the runtime registry first, then from this run's pinned observer.
     *
     * <p>The fallback is scoped by full run key and contract id, so an unregistered contract can only
     * resume the exact in-process observation that originally supplied it.
     */
    private RecoveryValidationResult validateRecovery(
            StoredRun stored,
            RunCheckpoint checkpoint,
            SessionSnapshot header,
            SuspensionBatch openSuspension,
            RunKey runKey) {
        String expectedFingerprint = checkpoint != null
                && checkpoint.output().contractFingerprint() != null
                ? checkpoint.output().contractFingerprint()
                : stored.outputContractFingerprint();
        return deps.recoveryValidator().validate(
                stored,
                checkpoint,
                header,
                stored.revision(),
                openSuspension,
                contractId -> resolveContractForRecovery(runKey, contractId, expectedFingerprint));
    }

    /** Resolves a registered contract matching the expected fingerprint before falling back to pinned handles. */
    private Optional<OutputContract<?>> resolveContractForRecovery(
            RunKey runKey, String contractId, String expectedFingerprint) {
        Optional<OutputContract<?>> registered = deps.contractResolver().apply(contractId);
        if (registered.isPresent()
                && expectedFingerprint != null
                && expectedFingerprint.equals(registered.get().fingerprint())) {
            return registered;
        }
        Optional<OutputContract<?>> pinned =
                findPinnedOutputContract(runKey, contractId, expectedFingerprint);
        return pinned.isPresent() ? pinned : registered;
    }

    /** Resolves only a contract pinned to a live handle for the exact local run identity. */
    Optional<OutputContract<?>> findPinnedOutputContract(RunKey runKey, String contractId) {
        return findPinnedOutputContract(runKey, contractId, null);
    }

    /** Resolves a pinned contract matching {@code runKey}, {@code contractId}, and optional fingerprint. */
    private Optional<OutputContract<?>> findPinnedOutputContract(
            RunKey runKey, String contractId, String expectedFingerprint) {
        if (runKey == null || contractId == null || !key.equals(runKey.sessionKey())) {
            return Optional.empty();
        }
        synchronized (stateLock) {
            if (matchesPinnedContract(activeRun, runKey, contractId, expectedFingerprint)) {
                return Optional.of(activeRun.outputContract());
            }
            DefaultAgentRun<?> suspended = suspendedRunsById.get(runKey.runId());
            if (matchesPinnedContract(suspended, runKey, contractId, expectedFingerprint)) {
                return Optional.of(suspended.outputContract());
            }
            DefaultAgentRun<?> reconcilable = reconcilableRunsById.get(runKey.runId());
            if (matchesPinnedContract(reconcilable, runKey, contractId, expectedFingerprint)) {
                return Optional.of(reconcilable.outputContract());
            }
            for (DefaultAgentRun<?> observer : observersByRunId.getOrDefault(runKey.runId(), List.of())) {
                if (matchesPinnedContract(observer, runKey, contractId, expectedFingerprint)) {
                    return Optional.of(observer.outputContract());
                }
            }
        }
        return Optional.empty();
    }

    /** Matches a pinned contract with optional fingerprint enforcement. */
    private static boolean matchesPinnedContract(
            DefaultAgentRun<?> observer,
            RunKey runKey,
            String contractId,
            String expectedFingerprint) {
        return expectedFingerprint == null
                ? matchesPinnedContract(observer, runKey, contractId)
                : matchesPinnedContractWithFingerprint(observer, runKey, contractId, expectedFingerprint);
    }

    /** Matches a pinned contract by full run identity and stable contract id. */
    private static boolean matchesPinnedContract(
            DefaultAgentRun<?> observer, RunKey runKey, String contractId) {
        OutputContract<?> pinned = observer == null || !observer.runKey().equals(runKey)
                ? null
                : observer.outputContract();
        return pinned != null && pinned.id().equals(contractId);
    }

    /** Reports terminal recovery rejection and fails only observers owned by this runtime. */
    private void reportRecoveryRejection(
            RunKey runKey,
            StoredRun validatedRun,
            RecoveryValidationResult.Rejected rejected,
            String action) {
        String reason = SensitiveDataSanitizer.sanitizeDiagnostic(rejected.reason(), MAX_DIAGNOSTIC_CHARS);
        if (!rejected.terminal()) {
            LOGGER.debug("Skipping {} for {}: code={}, reason={}", action, runKey, rejected.code(), reason);
            return;
        }
        if (isRecoveryRejectionSuperseded(runKey, validatedRun)) {
            LOGGER.debug(
                    "Skipping stale terminal recovery rejection for {} during {}: code={}",
                    runKey,
                    action,
                    rejected.code());
            return;
        }
        String registrationHint = isOutputContractRejection(rejected)
                ? "; recoverable structured runs require a matching contract registered with AgentRuntime.Builder.outputContract(...)"
                : "";
        LOGGER.warn(
                "Unable to {} for {}: code={}, reason={}{}",
                action,
                runKey,
                rejected.code(),
                reason,
                registrationHint);
        failLiveObserversForRecoveryRejection(runKey, rejected);
    }

    /** Returns whether durable state has moved past {@code validatedRun} so terminal rejection is stale. */
    private boolean isRecoveryRejectionSuperseded(RunKey runKey, StoredRun validatedRun) {
        try {
            Optional<StoredRun> freshOpt = deps.runStore().findRun(runKey);
            if (freshOpt.isEmpty()) {
                return true;
            }
            StoredRun fresh = freshOpt.get();
            if (fresh.state().isTerminal()) {
                return true;
            }
            if (validatedRun != null
                    && (fresh.revision() != validatedRun.revision()
                            || fresh.state() != validatedRun.state())) {
                return true;
            }
            return fresh.fence() != null && !fresh.fence().isExpiredAt(deps.clock().instant());
        } catch (RuntimeException readError) {
            LOGGER.debug(
                    "Deferring terminal recovery rejection for {} because supersession check failed: {}",
                    runKey,
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(readError), MAX_DIAGNOSTIC_CHARS));
            if (deps.acceptsNewWork().getAsBoolean()) {
                deps.pendingResumeScheduler().scheduleRetry(runKey, INIT_FAILURE_RETRY_BASE_MILLIS);
            }
            return true;
        }
    }

    /** Fails matching local observers without changing the shared durable run row. */
    void failLiveObserversForRecoveryRejection(
            RunKey runKey, RecoveryValidationResult.Rejected rejected) {
        if (!rejected.terminal()) {
            return;
        }
        if (isRecoveryRejectionSuperseded(runKey, null)) {
            return;
        }
        StoredRun freshRun = null;
        if (isOutputContractRejection(rejected)) {
            try {
                freshRun = deps.runStore().findRun(runKey).orElse(null);
            } catch (RuntimeException readError) {
                LOGGER.debug(
                        "Deferring output-contract recovery rejection for {} because run lookup failed: {}",
                        runKey,
                        SensitiveDataSanitizer.sanitizeDiagnostic(
                                extractMessage(readError), MAX_DIAGNOSTIC_CHARS));
                if (deps.acceptsNewWork().getAsBoolean()) {
                    deps.pendingResumeScheduler().scheduleRetry(runKey, INIT_FAILURE_RETRY_BASE_MILLIS);
                }
                return;
            }
        }
        JaException failure = recoveryRejectionException(runKey, rejected);
        List<DefaultAgentRun<?>> observers = new ArrayList<>();
        boolean releaseAdmissionRun;
        synchronized (stateLock) {
            if (activeRun != null && activeRun.runId().equals(runKey.runId())) {
                return;
            }
            if (isOutputContractRejection(rejected)
                    && freshRun != null
                    && freshRun.outputContractId() != null
                    && hasMatchingContractLocked(
                            runKey,
                            freshRun.outputContractId(),
                            freshRun.outputContractFingerprint())) {
                return;
            }
            List<DefaultAgentRun<?>> registered = observersByRunId.get(runKey.runId());
            if (registered != null) {
                for (DefaultAgentRun<?> observer : registered) {
                    if (observer.runKey().equals(runKey) && !containsIdentity(observers, observer)) {
                        observers.add(observer);
                    }
                }
                registered.removeIf(observer -> observer.runKey().equals(runKey));
                if (registered.isEmpty()) {
                    observersByRunId.remove(runKey.runId());
                }
            }
            DefaultAgentRun<?> reconcilable = reconcilableRunsById.get(runKey.runId());
            if (reconcilable != null && reconcilable.runKey().equals(runKey)) {
                reconcilableRunsById.remove(runKey.runId());
                if (!containsIdentity(observers, reconcilable)) {
                    observers.add(reconcilable);
                }
            }
            DefaultAgentRun<?> suspended = suspendedRunsById.get(runKey.runId());
            if (suspended != null && suspended.runKey().equals(runKey)) {
                suspendedRunsById.remove(runKey.runId());
                if (!containsIdentity(observers, suspended)) {
                    observers.add(suspended);
                }
            }
            releaseAdmissionRun = !hasTrackedHandleLocked(runKey.runId());
            if (releaseAdmissionRun) {
                carriedCompactionAccounting.remove(runKey.runId());
                initFailureRetryCounts.remove(runKey.runId());
                latestPublishedSegmentByRunId.remove(runKey.runId());
            }
        }
        for (DefaultAgentRun<?> observer : observers) {
            observer.failObservationDetached(failure);
        }
        if (releaseAdmissionRun) {
            deps.admissionController().releaseRun(runKey);
        }
    }

    /** Checks under {@code stateLock} whether a registered or pinned observer now supplies the contract. */
    private boolean hasMatchingContractLocked(
            RunKey runKey, String contractId, String expectedFingerprint) {
        Optional<OutputContract<?>> registered = deps.contractResolver().apply(contractId);
        if (registered.isPresent()
                && Objects.equals(registered.get().fingerprint(), expectedFingerprint)) {
            return true;
        }
        DefaultAgentRun<?> reconcilable = reconcilableRunsById.get(runKey.runId());
        if (matchesPinnedContractWithFingerprint(reconcilable, runKey, contractId, expectedFingerprint)) {
            return true;
        }
        DefaultAgentRun<?> suspended = suspendedRunsById.get(runKey.runId());
        if (matchesPinnedContractWithFingerprint(suspended, runKey, contractId, expectedFingerprint)) {
            return true;
        }
        for (DefaultAgentRun<?> observer : observersByRunId.getOrDefault(runKey.runId(), List.of())) {
            if (matchesPinnedContractWithFingerprint(observer, runKey, contractId, expectedFingerprint)) {
                return true;
            }
        }
        return false;
    }

    /** Matches a pinned observer contract by run key, contract id, and fingerprint. */
    private static boolean matchesPinnedContractWithFingerprint(
            DefaultAgentRun<?> observer,
            RunKey runKey,
            String contractId,
            String expectedFingerprint) {
        return matchesPinnedContract(observer, runKey, contractId)
                && Objects.equals(observer.outputContract().fingerprint(), expectedFingerprint);
    }

    /** Keeps the stable rejection code visible to callers without inventing a new public error enum. */
    private static JaException recoveryRejectionException(
            RunKey runKey, RecoveryValidationResult.Rejected rejected) {
        return JaException.suspensionConflict(
                "Recovery rejected for run '" + runKey.runId() + "' [" + rejected.code() + "]: "
                        + rejected.reason());
    }

    /** Identifies rejections whose recovery depends on a registered structured-output contract. */
    private static boolean isOutputContractRejection(RecoveryValidationResult.Rejected rejected) {
        return "OUTPUT_CONTRACT_MISSING".equals(rejected.code())
                || "OUTPUT_CONTRACT_MISMATCH".equals(rejected.code());
    }

    /** Resumes a recoverable or {@code READY}-suspended run after pre-claim validation via
     * {@link RecoveryValidator}, dispatching onto the shared executor under a fresh permit.
     */
    void resumeRun(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        if (!key.equals(runKey.sessionKey())) {
            throw JaException.invalidArgument("Run key does not belong to session " + sessionId());
        }
        deps.beginAdmission().run();
        try {
            StoredRun stored = deps.runStore().findRun(runKey)
                    .orElseThrow(() -> JaException.invalidArgument("Unknown run: " + runKey.runId()));
            RunCheckpoint checkpoint = deps.runStore().findCheckpoint(runKey).orElse(null);
            SessionSnapshot header = snapshot();
            SuspensionBatch openSuspension = deps.suspensionStore().findOpen(runKey).orElse(null);
            RecoveryValidationResult validation = validateRecovery(stored, checkpoint, header, openSuspension, runKey);
            if (validation instanceof RecoveryValidationResult.Rejected rejected) {
                reportRecoveryRejection(runKey, stored, rejected, "explicit resume");
                throw recoveryRejectionException(runKey, rejected);
            }

            if (!deps.acceptsNewWork().getAsBoolean()) {
                throw JaException.executionRejected(
                        "Agent runtime is not accepting run resumes (draining or closing)");
            }
            Optional<ExecutionAdmissionController.AdmissionPermit> permitOpt =
                    deps.runDispatcher().tryAcquireNonBlockingRunPermit(key.tenantId());
            if (permitOpt.isEmpty()) {
                throw JaException.executionRejected(
                        "No run admission permit available to resume run '" + runKey.runId() + "'");
            }
            ExecutionAdmissionController.AdmissionPermit runPermit = permitOpt.get();
            SessionLifecycle.SessionPermit permit = null;
            boolean transferred = false;
            try {
                permit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
                if (!deps.acceptsNewWork().getAsBoolean()) {
                    throw JaException.executionRejected(
                            "Agent runtime is not accepting run resumes (draining or closing)");
                }
                Instant now = deps.clock().instant();
                Optional<ExecutionFence> claimed = deps.runStore().claim(
                        runKey, deps.instanceId(), now, now.plus(deps.leaseDuration()));
                if (claimed.isEmpty()) {
                    return;
                }
                ExecutionFence fence = claimed.get();
                TraceContext traceContext = deps.runDispatcher().captureTraceContext();
                DefaultAgentRun<?> run = reuseOrCreateLiveRun(stored, permit.cancellation());
                run.fence(fence);
                run.registerObservers();
                ExecutionSegment segment = new ExecutionSegment(
                        run, fence, permit, runPermit, traceContext);
                boolean published;
                synchronized (stateLock) {
                    published = tryPublishRunSegmentLocked(run, segment, permit, false);
                }
                if (!published) {
                    settleUnpublishedRunForShutdown(run);
                    return;
                }
                transferred = true;
                dispatchSegment(run, segment);
            } finally {
                if (!transferred) {
                    closePermitsSafely(permit, runPermit);
                }
            }
        } finally {
            deps.endAdmission().run();
        }
    }

    /**
     * Resumes a {@code READY}-suspended run using permit-before-claim ordering and non-blocking
     * admission so a fast external answer arriving while the previous segment holds the session
     * slot defers cleanly and saturated nodes never waste leases.
     */
    void resumeReadyRun(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        if (!key.equals(runKey.sessionKey())) {
            throw JaException.invalidArgument("Run key does not belong to session " + sessionId());
        }
        deps.beginAdmission().run();
        try {
            if (!deps.acceptsNewWork().getAsBoolean()) {
                return;
            }
            SessionLifecycle.SessionPermit permit;
            boolean redispatchAfterEviction = false;
            synchronized (stateLock) {
                try {
                    permit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
                } catch (SessionBusyException busy) {
                    markPendingSignalLocked(runKey.runId(), PendingSignal.RESUME_READY);
                    return;
                } catch (JaException closed) {
                    if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                        redispatchAfterEviction = true;
                        permit = null;
                    } else {
                        throw closed;
                    }
                }
            }
            if (redispatchAfterEviction) {
                if (deps.acceptsNewWork().getAsBoolean()) {
                    deps.pendingResumeScheduler().enqueue(runKey);
                }
                return;
            }
            ExecutionAdmissionController.AdmissionPermit runPermit = null;
            boolean transferred = false;
            boolean deferForPermit = false;
            try {
                Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
                if (storedOpt.isEmpty() || storedOpt.get().state().isTerminal()) {
                    return;
                }
                Optional<SessionSnapshot> headerOpt = deps.sessionStore().find(key);
                if (headerOpt.isEmpty()) {
                    return;
                }
                StoredRun stored = storedOpt.get();
                RunCheckpoint checkpoint = deps.runStore().findCheckpoint(runKey).orElse(null);
                SuspensionBatch openSuspension = deps.suspensionStore().findOpen(runKey).orElse(null);
                RecoveryValidationResult validation =
                        validateRecovery(stored, checkpoint, headerOpt.get(), openSuspension, runKey);
                if (validation instanceof RecoveryValidationResult.Rejected rejected) {
                    reportRecoveryRejection(runKey, stored, rejected, "READY resume");
                    return;
                }
                if (!deps.acceptsNewWork().getAsBoolean()) {
                    return;
                }
                Optional<ExecutionAdmissionController.AdmissionPermit> acquired =
                        deps.runDispatcher().tryAcquireNonBlockingRunPermit(key.tenantId());
                if (acquired.isEmpty()) {
                    LOGGER.debug(
                            "Deferring READY resume for {} because no run permit is available",
                            runKey);
                    deferForPermit = true;
                    return;
                }
                runPermit = acquired.get();
                Instant now = deps.clock().instant();
                ExecutionFence fence;
                if (isLocallyReusableFence(stored, now)) {
                    fence = stored.fence();
                } else {
                    if (!deps.acceptsNewWork().getAsBoolean()) {
                        return;
                    }
                    Optional<ExecutionFence> claimed = deps.runStore().claim(
                            runKey, deps.instanceId(), now, now.plus(deps.leaseDuration()));
                    if (claimed.isEmpty()) {
                        Optional<StoredRun> locallyOwned = reconcileOwnedFenceAfterEmptyClaim(runKey, now);
                        if (locallyOwned.isEmpty()) {
                            return;
                        }
                        stored = locallyOwned.get();
                        fence = stored.fence();
                    } else {
                        fence = claimed.get();
                    }
                }
                TraceContext traceContext = deps.runDispatcher().captureTraceContext();
                DefaultAgentRun<?> run = reuseOrCreateLiveRun(stored, permit.cancellation());
                run.fence(fence);
                run.registerObservers();
                ExecutionSegment segment = new ExecutionSegment(
                        run, fence, permit, runPermit, traceContext);
                boolean published;
                synchronized (stateLock) {
                    published = tryPublishRunSegmentLocked(run, segment, permit, false);
                }
                if (!published) {
                    settleUnpublishedRunForShutdown(run);
                    return;
                }
                transferred = true;
                dispatchSegment(run, segment);
            } finally {
                if (!transferred) {
                    closePermitsSafely(permit, runPermit);
                    if (deferForPermit) {
                        // Enqueue AFTER releasing the session permit so the lost-wakeup probe in
                        // AgentRuntime.enqueuePendingResume can acquire it without hitting SessionBusy.
                        deps.pendingResumeScheduler().enqueue(runKey);
                    }
                }
            }
        } finally {
            deps.endAdmission().run();
        }
    }

    /**
     * Resumes a deferred {@code READY}-suspended or operator-resolved run transferring ownership of
     * a pre-acquired {@code runPermit} without re-enqueuing on contention.
     */
    void resumeWithPreAcquiredPermit(
            RunKey runKey, ExecutionAdmissionController.AdmissionPermit runPermit) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(runPermit, "runPermit");
        if (!key.equals(runKey.sessionKey()) || !deps.acceptsNewWork().getAsBoolean()) {
            runPermit.close();
            return;
        }
        SessionLifecycle.SessionPermit permit = null;
        boolean transferred = false;
        boolean redispatchAfterEviction = false;
        try {
            synchronized (stateLock) {
                if (activeRun != null && activeRun.runId().equals(runKey.runId())) {
                    markPendingSignalLocked(runKey.runId(), PendingSignal.RESUME_READY);
                    return;
                }
                try {
                    permit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
                } catch (SessionBusyException busy) {
                    markPendingSignalLocked(runKey.runId(), PendingSignal.RESUME_READY);
                    return;
                } catch (JaException closed) {
                    if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                        redispatchAfterEviction = true;
                        return;
                    }
                    throw closed;
                }
            }
            Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
            if (storedOpt.isEmpty() || storedOpt.get().state().isTerminal()) {
                return;
            }
            StoredRun stored = storedOpt.get();
            if (stored.state() == RunState.OUTCOME_UNKNOWN) {
                return;
            }
            Optional<SessionSnapshot> headerOpt = deps.sessionStore().find(key);
            if (headerOpt.isEmpty()) {
                return;
            }
            RunCheckpoint checkpoint = deps.runStore().findCheckpoint(runKey).orElse(null);
            SuspensionBatch openSuspension = deps.suspensionStore().findOpen(runKey).orElse(null);
            if (stored.state() == RunState.SUSPENDED
                    && (openSuspension == null || openSuspension.state() != SuspensionState.READY)) {
                return;
            }
            RecoveryValidationResult validation =
                    validateRecovery(stored, checkpoint, headerOpt.get(), openSuspension, runKey);
            if (validation instanceof RecoveryValidationResult.Rejected rejected) {
                reportRecoveryRejection(runKey, stored, rejected, "deferred resume");
                return;
            }
            Instant now = deps.clock().instant();
            ExecutionFence effectiveFence;
            if (isLocallyReusableFence(stored, now)) {
                effectiveFence = stored.fence();
            } else {
                Optional<ExecutionFence> claimed = deps.runStore().claim(
                        runKey, deps.instanceId(), now, now.plus(deps.leaseDuration()));
                if (claimed.isEmpty()) {
                    Optional<StoredRun> locallyOwned = reconcileOwnedFenceAfterEmptyClaim(runKey, now);
                    if (locallyOwned.isEmpty()) {
                        return;
                    }
                    stored = locallyOwned.get();
                    effectiveFence = stored.fence();
                } else {
                    effectiveFence = claimed.get();
                }
            }
            TraceContext traceContext = deps.runDispatcher().captureTraceContext();
            DefaultAgentRun<?> run = reuseOrCreateLiveRun(stored, permit.cancellation());
            run.fence(effectiveFence);
            run.registerObservers();
            ExecutionSegment segment = new ExecutionSegment(
                    run, effectiveFence, permit, runPermit, traceContext);
            boolean published;
            synchronized (stateLock) {
                published = tryPublishRunSegmentLocked(run, segment, permit, false);
            }
            if (!published) {
                settleUnpublishedRunForShutdown(run);
                return;
            }
            transferred = true;
            dispatchSegment(run, segment);
        } finally {
            if (!transferred) {
                closePermitsSafely(permit, runPermit);
                if (redispatchAfterEviction && deps.acceptsNewWork().getAsBoolean()) {
                    deps.pendingResumeScheduler().enqueue(runKey);
                }
            }
        }
    }

    /**
     * Records a pending {@code CHILD_WAIT} re-check when a child terminates while this session
     * still holds an active execution permit, avoiding claim/check races during parking.
     *
     * @return {@code true} when deferred until permit release, {@code false} when safe to check now
     */
    boolean deferChildWaitIfBusy(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        synchronized (stateLock) {
            if (activePermit != null) {
                markPendingSignalLocked(runKey.runId(), PendingSignal.CHECK_CHILD_WAIT);
                return true;
            }
            return false;
        }
    }

    /**
     * Dispatches an already-claimed execution fence (for example from {@code RunRecoveryScanner})
     * under a fresh local session permit and optional pre-acquired run permit.
     */
    void advanceClaimedRun(RunKey runKey, ExecutionFence fence) {
        advanceClaimedRun(runKey, fence, null);
    }

    /**
     * Dispatches an already-claimed execution fence transferring ownership of {@code runPermit}
     * (when provided by the recovery scanner) into {@link ExecutionSegment}.
     */
    void advanceClaimedRun(
            RunKey runKey,
            ExecutionFence fence,
            ExecutionAdmissionController.AdmissionPermit runPermit) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(fence, "fence");
        if (!key.equals(runKey.sessionKey())) {
            if (runPermit != null) {
                runPermit.close();
            }
            throw JaException.invalidArgument("Run key does not belong to session " + sessionId());
        }
        ExecutionAdmissionController.AdmissionPermit effectiveRunPermit = runPermit;
        SessionLifecycle.SessionPermit permit = null;
        boolean transferred = false;
        boolean deferForPermit = false;
        boolean redispatchAfterEviction = false;
        try {
            Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
            if (storedOpt.isEmpty() || storedOpt.get().state().isTerminal()) {
                return;
            }
            StoredRun stored = storedOpt.get();
            Instant now = deps.clock().instant();
            if (fence.isExpiredAt(now)
                    || !deps.instanceId().equals(fence.ownerId())
                    || stored.fence() == null
                    || !deps.instanceId().equals(stored.fence().ownerId())
                    || stored.fence().generation() != fence.generation()
                    || stored.fence().isExpiredAt(now)) {
                LOGGER.debug(
                        "Skipping stale advanceClaimedRun for {} (suppliedFence={}, durableFence={})",
                        runKey,
                        fence,
                        stored.fence());
                return;
            }
            if (effectiveRunPermit == null) {
                Optional<ExecutionAdmissionController.AdmissionPermit> acquired =
                        deps.runDispatcher().tryAcquireNonBlockingRunPermit(key.tenantId());
                if (acquired.isEmpty()) {
                    LOGGER.debug(
                            "Deferring advanceClaimedRun for {} because no run permit is available",
                            runKey);
                    deferForPermit = true;
                    return;
                }
                effectiveRunPermit = acquired.get();
            }
            synchronized (stateLock) {
                if (activeRun != null && activeRun.runId().equals(runKey.runId())) {
                    markPendingSignalLocked(runKey.runId(), PendingSignal.RESUME_READY);
                    return;
                }
                try {
                    permit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
                } catch (SessionBusyException busy) {
                    markPendingSignalLocked(runKey.runId(), PendingSignal.RESUME_READY);
                    return;
                } catch (JaException closed) {
                    if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                        redispatchAfterEviction = true;
                        return;
                    }
                    throw closed;
                }
            }
            TraceContext traceContext = deps.runDispatcher().captureTraceContext();
            DefaultAgentRun<?> run = reuseOrCreateLiveRun(stored, permit.cancellation());
            run.fence(fence);
            run.registerObservers();
            ExecutionSegment segment = new ExecutionSegment(
                    run, fence, permit, effectiveRunPermit, traceContext);
            boolean published;
            synchronized (stateLock) {
                published = tryPublishRunSegmentLocked(run, segment, permit, false);
            }
            if (!published) {
                settleUnpublishedRunForShutdown(run);
                return;
            }
            transferred = true;
            dispatchSegment(run, segment);
        } finally {
            if (!transferred) {
                closePermitsSafely(permit, effectiveRunPermit);
                if ((deferForPermit || redispatchAfterEviction) && deps.acceptsNewWork().getAsBoolean()) {
                    deps.pendingResumeScheduler().enqueue(runKey);
                }
            }
        }
    }

    /** Re-checks fresh durable ownership after an empty claim to adopt an unexpired local fence. */
    private Optional<StoredRun> reconcileOwnedFenceAfterEmptyClaim(RunKey runKey, Instant now) {
        return deps.runStore().findRun(runKey)
                .filter(refreshed -> isLocallyReusableFence(refreshed, now));
    }

    /** Returns whether {@code stored} is runnable and holds an unexpired fence owned by this runtime. */
    private boolean isLocallyReusableFence(StoredRun stored, Instant now) {
        return stored != null
                && (stored.state() == RunState.ACCEPTED
                        || stored.state() == RunState.RUNNING
                        || stored.state() == RunState.CANCEL_REQUESTED)
                && stored.fence() != null
                && deps.instanceId().equals(stored.fence().ownerId())
                && !stored.fence().isExpiredAt(now);
    }

    /**
     * Starts an already-admitted child session run using non-blocking admission so single-permit
     * runtimes never deadlock parent-child execution.
     */
    <T> CompletionStage<io.github.kongweiguang.ja.agent.subrun.ChildRunResult<T>> startChildRun(
            io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission admission,
            UserMessage taskMessage,
            RunProfileSnapshot effectiveProfile,
            OutputContract<T> output,
            CancellationTokenSource childCancellation) {
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(taskMessage, "taskMessage");
        Objects.requireNonNull(effectiveProfile, "effectiveProfile");
        Objects.requireNonNull(childCancellation, "childCancellation");
        Optional<ExecutionAdmissionController.AdmissionPermit> permitOpt =
                deps.runDispatcher().tryAcquireNonBlockingRunPermit(key.tenantId());
        if (permitOpt.isEmpty() && deps.pendingChildScheduler() != null) {
            // Defer execution until an active segment releases its run permit so maxGlobal=1 never deadlocks.
            return deps.pendingChildScheduler().enqueue(
                    admission, effectiveProfile, output, childCancellation);
        }
        ExecutionAdmissionController.AdmissionPermit runPermit = permitOpt.orElseThrow(() ->
                JaException.executionRejected(
                        "No run admission permit available to start child run '"
                                + admission.initialRun().runId() + "'"));
        return startChildRunWithPermit(admission, effectiveProfile, output, childCancellation, runPermit);
    }

    /**
     * Starts an already-admitted child run transferring ownership of a pre-acquired
     * {@code runPermit} into {@link ExecutionSegment}.
     */
    <T> CompletionStage<io.github.kongweiguang.ja.agent.subrun.ChildRunResult<T>> startChildRunWithPermit(
            io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission admission,
            RunProfileSnapshot effectiveProfile,
            OutputContract<T> output,
            CancellationTokenSource childCancellation,
            ExecutionAdmissionController.AdmissionPermit runPermit) {
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(effectiveProfile, "effectiveProfile");
        Objects.requireNonNull(childCancellation, "childCancellation");
        Objects.requireNonNull(runPermit, "runPermit");
        StoredRun stored = admission.initialRun();
        RunKey runKey = stored.key();
        ExecutionFence fence = admission.fence();
        SessionLifecycle.SessionPermit permit = null;
        boolean transferred = false;
        try {
            Instant now = deps.clock().instant();
            if (fence == null || fence.isExpiredAt(now)) {
                Optional<ExecutionFence> claimed = deps.runStore().claim(
                        runKey, deps.instanceId(), now, now.plus(deps.leaseDuration()));
                if (claimed.isEmpty()) {
                    return reconcileUnclaimedChildOutcome(runKey, output);
                }
                fence = claimed.get();
            }
            try {
                permit = lifecycle.acquire(SessionLifecycle.Operation.RUN);
            } catch (JaException closed) {
                if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                    throw shutdownObservationError();
                }
                throw closed;
            }
            TraceContext traceContext = deps.runDispatcher().captureTraceContext();
            ResolvedRunProfile resolvedProfile = resolvedProfileFor(effectiveProfile);
            RunProfile profile = resolvedProfile.definition();
            Integer effectiveMaxTokens = effectiveProfile.maxTokens() != null
                    ? effectiveProfile.maxTokens()
                    : deps.maxTokens();
            Double effectiveTemperature = effectiveProfile.temperature() != null
                    ? effectiveProfile.temperature()
                    : deps.temperature();
            DefaultAgentRun<T> run = createLiveRun(
                    runKey,
                    RunState.ACCEPTED,
                    childCancellation,
                    output,
                    profile,
                    effectiveMaxTokens,
                    effectiveTemperature);
            run.resolvedProfile(resolvedProfile);
            run.fence(fence);
            run.registerObservers();
            ExecutionSegment segment = new ExecutionSegment(
                    run, fence, permit, runPermit, traceContext);
            boolean published;
            synchronized (stateLock) {
                published = tryPublishRunSegmentLocked(run, segment, permit, true);
            }
            if (!published) {
                settleUnpublishedRunForShutdown(run);
                throw shutdownObservationError();
            }
            transferred = true;
            dispatchSegment(run, segment);
            return run.result().thenApply(result -> new io.github.kongweiguang.ja.agent.subrun.ChildRunResult<>(
                    runKey,
                    result.state(),
                    result.finalMessage() == null ? "" : result.finalMessage().text(),
                    result.value(),
                    result.usage(),
                    result.failure()));
        } finally {
            if (!transferred) {
                closePermitsSafely(permit, runPermit);
            }
        }
    }

    /**
     * Reattaches an idempotent child retry to its original run, resuming durable work only when
     * no live owner already exists. This avoids creating a second child after a profile hot-update.
     */
    <T> CompletionStage<io.github.kongweiguang.ja.agent.subrun.ChildRunResult<T>> resumeChildRun(
            RunKey runKey,
            OutputContract<T> output,
            CancellationTokenSource childCancellation) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(childCancellation, "childCancellation");
        if (!key.equals(runKey.sessionKey())) {
            throw JaException.invalidArgument("Child run key does not belong to this session");
        }
        StoredRun stored = deps.runStore().findRun(runKey)
                .orElseThrow(() -> JaException.invalidArgument("Unknown child run: " + runKey.runId()));
        if (stored.state().isTerminal()) {
            AgentResult<T> result = deps.resultResolver().resolveStrict(stored, output);
            return CompletableFuture.completedFuture(new io.github.kongweiguang.ja.agent.subrun.ChildRunResult<>(
                    runKey,
                    result.state(),
                    result.finalMessage() == null ? "" : result.finalMessage().text(),
                    result.value(),
                    result.usage(),
                    result.failure()));
        }
        if (stored.state() == RunState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "Child run '" + runKey.runId() + "' requires operator resolution before retry");
        }

        Optional<AgentRun<?>> existing = findRun(runKey.runId());
        if (existing.isPresent()
                && existing.get() instanceof DefaultAgentRun<?> handle
                && !handle.isRestoredSnapshot()
                && !handle.state().isTerminal()) {
            if (stored.state() != RunState.SUSPENDED) {
                return childResultStage(runKey, existing.get());
            }
            // An OPEN wait still belongs to the original handle. READY/CANCELLED and missing
            // batches go through the validator instead of being hidden by a live facade.
            if (deps.suspensionStore().findOpen(runKey)
                    .map(batch -> batch.state() == SuspensionState.OPEN)
                    .orElse(false)) {
                return childResultStage(runKey, existing.get());
            }
        }

        try {
            if (stored.state() == RunState.SUSPENDED) {
                resumeReadyRun(runKey);
            } else {
                resumeRun(runKey);
            }
        } catch (SessionBusyException busy) {
            // The winning admission may have acquired the child session permit between our
            // durable replay read and this resume. Reattach to its observer rather than turning
            // an idempotent retry into a second execution or a spurious conflict.
            AgentRun<?> busyHandle = findRun(runKey.runId())
                    .orElseGet(() -> existing.orElseThrow());
            return childResultStage(runKey, busyHandle);
        }
        AgentRun<?> resumed = findRun(runKey.runId())
                .orElseThrow(() -> JaException.runAdmissionOutcomeUnknown(
                        "Child run '" + runKey.runId() + "' disappeared during retry reattachment",
                        null));
        return childResultStage(runKey, resumed);
    }

    /** Maps a typed or wildcard run result onto the child facade without losing its identity. */
    @SuppressWarnings("unchecked")
    private <T> CompletionStage<io.github.kongweiguang.ja.agent.subrun.ChildRunResult<T>> childResultStage(
            RunKey runKey, AgentRun<?> run) {
        return run.result().thenApply(result -> new io.github.kongweiguang.ja.agent.subrun.ChildRunResult<>(
                runKey,
                result.state(),
                result.finalMessage() == null ? "" : result.finalMessage().text(),
                (T) result.value(),
                result.usage(),
                result.failure()));
    }

    /**
     * Nudges only a locally resident run handle's cancellation token without issuing a duplicate
     * durable {@code requestCancel} store write.
     */
    void cancelLocalHandle(String runId, String reason) {
        Objects.requireNonNull(runId, "runId");
        String safeReason = normalizeAbortReason(reason);
        DefaultAgentRun<?> target;
        synchronized (stateLock) {
            target = liveOrSuspendedLocked(runId);
        }
        if (target != null && !target.state().isTerminal()) {
            target.cancellationSource().cancel(safeReason);
        }
    }

    /**
     * Reconciles a queued child run's authoritative durable state when claiming its expired lease
     * fails, preventing fabricated {@code CANCELLED} outcomes when another worker owns or finished it.
     */
    private <T> CompletionStage<io.github.kongweiguang.ja.agent.subrun.ChildRunResult<T>>
            reconcileUnclaimedChildOutcome(RunKey childKey, OutputContract<T> output) {
        try {
            Optional<StoredRun> storedOpt = deps.runStore().findRun(childKey);
            if (storedOpt.isEmpty()) {
                return CompletableFuture.failedFuture(
                        JaException.runAdmissionOutcomeUnknown(
                                "Child run '" + childKey.runId()
                                        + "' durable record is missing and cannot be claimed; "
                                        + "reconcile before retrying",
                                null));
            }
            StoredRun stored = storedOpt.get();
            if (stored.state().isTerminal()) {
                @SuppressWarnings("unchecked")
                AgentResult<T> resolved = output != null
                        ? deps.resultResolver().resolveStrict(stored, output)
                        : (AgentResult<T>) deps.resultResolver().resolveWithRegisteredContract(stored);
                return CompletableFuture.completedFuture(
                        new io.github.kongweiguang.ja.agent.subrun.ChildRunResult<>(
                                childKey,
                                resolved.state(),
                                resolved.finalMessage() == null ? "" : resolved.finalMessage().text(),
                                resolved.value(),
                                resolved.usage(),
                                resolved.failure()));
            }
            return CompletableFuture.failedFuture(
                    JaException.runAdmissionOutcomeUnknown(
                            "Child run '" + childKey.runId()
                                    + "' could not be claimed and remains non-terminal (state="
                                    + stored.state() + ")",
                            null));
        } catch (RuntimeException error) {
            return CompletableFuture.failedFuture(
                    JaException.runAdmissionOutcomeUnknown(
                            "Child run '" + childKey.runId()
                                    + "' could not be claimed or reconciled",
                            error));
        }
    }

    /** Returns {@code true} when runtime or session shutdown requested detachment of {@code runId}. */
    boolean isShutdownRequested(String runId) {
        if (lifecycle.isClosing() || lifecycle.isClosed()) {
            return true;
        }
        synchronized (stateLock) {
            DefaultAgentRun<?> live = liveOrSuspendedLocked(runId);
            return live != null && live.isShutdownRequested();
        }
    }

    /**
     * Marks shutdown intent on all local handles for {@code runId} before cancelling their
     * cooperative token so rolling shutdown never masquerades as durable user cancellation.
     */
    void interruptLocalForShutdown(String runId, String reason) {
        Objects.requireNonNull(runId, "runId");
        String safeReason = normalizeAbortReason(reason);
        List<DefaultAgentRun<?>> targets;
        synchronized (stateLock) {
            targets = new ArrayList<>(2);
            DefaultAgentRun<?> live = liveOrSuspendedLocked(runId);
            if (live != null) {
                targets.add(live);
            }
            List<DefaultAgentRun<?>> observers = observersByRunId.get(runId);
            if (observers != null) {
                for (DefaultAgentRun<?> observer : observers) {
                    if (!containsIdentity(targets, observer)) {
                        targets.add(observer);
                    }
                }
            }
        }
        for (DefaultAgentRun<?> target : targets) {
            target.markShutdownRequested();
            if (!target.state().isTerminal()) {
                target.cancellationSource().cancel(safeReason);
            }
        }
    }

    /**
     * Reconciles locally pinned non-terminal handles against authoritative store state using
     * batched {@code findRunStatuses}; performs zero store IO when no handle is pinned locally.
     *
     * @return number of handles reconciled to a terminal state
     */
    int reconcileLocalHandles() {
        List<RunKey> pinnedKeys;
        synchronized (stateLock) {
            if (suspendedRunsById.isEmpty()
                    && reconcilableRunsById.isEmpty()
                    && observersByRunId.isEmpty()
                    && activeRun == null) {
                return 0;
            }
            Map<String, RunKey> uniqueKeys = new LinkedHashMap<>();
            for (DefaultAgentRun<?> run : suspendedRunsById.values()) {
                uniqueKeys.putIfAbsent(run.runId(), run.runKey());
            }
            for (DefaultAgentRun<?> run : reconcilableRunsById.values()) {
                uniqueKeys.putIfAbsent(run.runId(), run.runKey());
            }
            for (List<DefaultAgentRun<?>> list : observersByRunId.values()) {
                for (DefaultAgentRun<?> run : list) {
                    uniqueKeys.putIfAbsent(run.runId(), run.runKey());
                }
            }
            if (activeRun != null) {
                uniqueKeys.putIfAbsent(activeRun.runId(), activeRun.runKey());
            }
            pinnedKeys = new ArrayList<>(uniqueKeys.values());
        }
        AtomicInteger completedCount = new AtomicInteger();
        deps.runReconciler().reconcile(
                pinnedKeys,
                terminal -> {
                    if (applyReconciledTerminal(terminal)) {
                        completedCount.incrementAndGet();
                    }
                },
                this::applyReconciledCancel,
                this::applyReconciledSuspended,
                this::applyReconciledMissing);
        return completedCount.get();
    }

    /** Settles and removes locally tracked handles once authoritative store lookup confirms absence. */
    private void applyReconciledMissing(RunKey runKey) {
        JaException missing = JaException.runAdmissionOutcomeUnknown(
                "Durable run record is no longer available", null);
        completeExceptionallyAllObservers(runKey, missing, null);
    }

    /** Checks whether a pinned {@code SUSPENDED} run has a {@code READY} batch waiting for capacity. */
    private void applyReconciledSuspended(RunKey runKey) {
        if (!deps.acceptsNewWork().getAsBoolean()) {
            return;
        }
        Optional<SuspensionBatch> openOpt = deps.suspensionStore().findOpen(runKey);
        if (openOpt.isPresent() && openOpt.get().state() == SuspensionState.READY) {
            resumeReadyRun(runKey);
        }
    }

    /**
     * Completes and evicts local observers silently once peer durable termination is confirmed.
     *
     * @return {@code false} when a local segment or deferred owner callback still owns terminal publication
     */
    private boolean applyReconciledTerminal(RunReconciler.ReconciledTerminal terminal) {
        String runId = terminal.storedRun().runId();
        synchronized (stateLock) {
            if ((activeRun != null && activeSegment != null && activeRun.runId().equals(runId))
                    || hasPendingTerminalPublicationLocked(runId)) {
                // The owning local segment retains sole ownership of its cursor-bearing terminal event.
                return false;
            }
        }
        completeAllObserversSilently(
                terminal.storedRun().key(), terminal.storedRun(), terminal.result());
        return true;
    }

    /** Checks local handles for an owner callback already queued to publish this run's terminal event. */
    private boolean hasPendingTerminalPublicationLocked(String runId) {
        if (activeRun != null
                && activeRun.runId().equals(runId)
                && activeRun.isTerminalPublicationPending()) {
            return true;
        }
        DefaultAgentRun<?> suspended = suspendedRunsById.get(runId);
        if (suspended != null && suspended.isTerminalPublicationPending()) {
            return true;
        }
        DefaultAgentRun<?> reconcilable = reconcilableRunsById.get(runId);
        if (reconcilable != null && reconcilable.isTerminalPublicationPending()) {
            return true;
        }
        for (DefaultAgentRun<?> observer : observersByRunId.getOrDefault(runId, List.of())) {
            if (observer.isTerminalPublicationPending()) {
                return true;
            }
        }
        return false;
    }

    /** Propagates an externally persisted {@code CancellationIntent} to a locally held handle. */
    private void applyReconciledCancel(RunStatus status) {
        DefaultAgentRun<?> handle;
        synchronized (stateLock) {
            handle = liveOrSuspendedLocked(status.runKey().runId());
        }
        if (handle != null && !handle.state().isTerminal()) {
            String reason = status.cancellation() != null
                    ? status.cancellation().reason()
                    : "Cancel requested";
            handle.cancellationSource().cancel(normalizeAbortReason(reason));
        }
    }

    /** Requests cooperative and durable cancellation of a live, suspended, or durable run in this session. */
    void abortRun(String runId, String reason) {
        Objects.requireNonNull(runId, "runId");
        DefaultAgentRun<?> target;
        synchronized (stateLock) {
            target = liveOrSuspendedLocked(runId);
        }
        if (target != null) {
            target.abort(reason);
            return;
        }
        Optional<StoredRun> stored = deps.runStore().findRun(RunKey.of(key, runId));
        if (stored.isPresent() && !stored.get().state().isTerminal()) {
            DefaultAgentRun<?> restored = DefaultAgentRun.restoredSnapshot(
                    stored.get(),
                    resolveRegisteredContract(stored.get()),
                    deps.liveEventChannel(),
                    deps.streamEpoch(),
                    deps.clock(),
                    this::abortHandle);
            wireLiveSequence(restored);
            abortHandle(restored, reason);
        }
    }

    /** Returns the per-session context manager for usage anchoring and pruning. */
    ContextManager contextManager() {
        return contextManager;
    }

    /** Returns the lifecycle coordinator for runtime idle and eviction checks. */
    SessionLifecycle lifecycle() {
        return lifecycle;
    }

    /** Returns the current durable session header or throws {@link SessionNotFoundException}. */
    SessionSnapshot snapshot() {
        return deps.sessionStore().find(key)
                .orElseThrow(() -> new SessionNotFoundException(sessionId()));
    }

    /** Builds an attachment resolver materializing durable references scoped to this session. */
    AttachmentResolver attachmentResolver() {
        return reference -> {
            StoredAttachment stored = deps.sessionStore().findAttachment(key, reference.attachmentId())
                    .orElseThrow(() -> JaException.protocolError(
                            "Stored attachment is missing: " + reference.attachmentId()));
            if (!stored.reference().equals(reference)) {
                throw JaException.protocolError(
                        "Stored attachment metadata mismatch: " + reference.attachmentId());
            }
            String base64 = Base64.getEncoder().encodeToString(stored.content());
            return switch (reference.modality()) {
                case IMAGE -> new ImageContent(base64, reference.mimeType());
                case PDF, TEXT_DOCUMENT ->
                        new DocumentContent(base64, reference.mimeType(), reference.fileName());
                case TEXT -> throw JaException.protocolError(
                        "Unsupported persisted attachment modality: " + reference.modality());
                default -> throw JaException.protocolError(
                        "Unsupported persisted attachment modality: " + reference.modality());
            };
        };
    }

    /**
     * Schedules a run transitioned back to {@code RUNNING}/{@code CANCEL_REQUESTED} after manual
     * resolution through the retry-capable pending-resume pump so permit contention, active-segment
     * overlap, session eviction, and transient post-commit store errors all recover automatically.
     */
    private void dispatchResolvedRun(StoredRun run) {
        if (!deps.acceptsNewWork().getAsBoolean()) {
            return;
        }
        deps.pendingResumeScheduler().enqueue(run.key());
    }

    /**
     * Submits one fenced {@link ExecutionSegment} through {@link RunDispatcher}, converging
     * pre-admission or during-park cancellation and only publishing local terminal state when
     * durable state confirms it.
     */
    private void dispatchSegment(DefaultAgentRun<?> run, ExecutionSegment segment) {
        deps.runDispatcher().dispatch(
                segment,
                held -> {
                    boolean isLatestSegment;
                    synchronized (stateLock) {
                        isLatestSegment = latestPublishedSegmentByRunId.get(run.runId()) == held;
                        if (isLatestSegment) {
                            if (!held.isLeaseReacquireRequested() || held.hasDurableProgressCommitted()) {
                                initFailureRetryCounts.remove(run.runId());
                            }
                            if (held.carriedAccounting() != null) {
                                carriedCompactionAccounting.put(
                                        run.runId(),
                                        ExecutionSegment.mergeCarriedAccounting(
                                                carriedCompactionAccounting.get(run.runId()),
                                                held.carriedAccounting()));
                            } else if (held.isCarriedAccountingPersisted()) {
                                carriedCompactionAccounting.remove(run.runId());
                            }
                        }
                    }
                    if (!isLatestSegment) {
                        return;
                    }
                    boolean pendingCancel = run.consumePendingCancelWhileParking();
                    if (run.terminalResult() == null
                            && !run.state().isTerminal()
                            && (pendingCancel
                                    || run.state() == RunState.CANCEL_REQUESTED
                                    || run.cancellation().isCancelled())) {
                        finalizePreAdmissionCancel(run, held);
                    }
                },
                (held, error) -> reconcileUnexpectedExecutionFailure(held, run, error),
                (held, error, report) -> handlePostPersistDispatchFailure(run, error, report),
                held -> onSegmentExited(run, held));
    }

    /**
     * Handles post-persist executor rejection according to the authoritative durable outcome,
     * preserving compensation commit accounting and keeping unresolved handles reconcilable.
     */
    private void handlePostPersistDispatchFailure(
            DefaultAgentRun<?> run,
            Throwable error,
            RunDispatcher.DispatchFailureReport report) {
        RunDispatcher.DispatchFailureOutcome outcome = report.outcome();
        switch (outcome) {
            case DURABLY_FAILED -> {
                if (report.compensationCommit() != null) {
                    completeFromCompensationCommit(run, report.compensationCommit(), error);
                } else {
                    completeFailedUnexpectedly(run, error);
                }
            }
            case ALREADY_TERMINAL -> reconcileOrCompleteTerminal(run, error);
            case RECOVERABLE, OWNERSHIP_LOST, OUTCOME_UNKNOWN -> {
                boolean settled = retainReconcilableOrFailForShutdown(run);
                if (!settled) {
                    LOGGER.warn(
                            "Retaining reconcilable non-terminal handle for run {} after dispatch failure (outcome={})",
                            run.runId(),
                            outcome);
                }
            }
            default -> throw new IllegalStateException(
                    "Unhandled dispatch failure outcome: " + outcome);
        }
    }

    /** Reconciles an unexpected exception escaping {@code RunEngine.advance} against store state. */
    private void reconcileUnexpectedExecutionFailure(
            ExecutionSegment segment, DefaultAgentRun<?> run, Throwable error) {
        try {
            Optional<StoredRun> storedOpt = deps.runStore().findRun(run.runKey());
            if (storedOpt.isPresent()) {
                StoredRun stored = storedOpt.get();
                if (stored.state().isTerminal()) {
                    synchronized (stateLock) {
                        initFailureRetryCounts.remove(run.runId());
                    }
                    completeFromStoredTerminal(run, stored, extractMessage(error));
                    return;
                }
                if (!retainReconcilableOrFailForShutdown(run)) {
                    if (shouldScheduleInitFailureRetry(segment, stored.state(), error)) {
                        scheduleSegmentInitRetry(segment, run.runKey(), error);
                    } else {
                        LOGGER.warn(
                                "Unexpected execution error for non-terminal run {} (durable state={}); retaining reconcilable handle",
                                run.runId(),
                                stored.state());
                    }
                }
                return;
            }
        } catch (RuntimeException readError) {
            if (!retainReconcilableOrFailForShutdown(run)
                    && shouldScheduleInitFailureRetry(segment, null, error)) {
                scheduleSegmentInitRetry(segment, run.runKey(), error);
            }
            LOGGER.warn(
                    "Unable to verify durable state after execution error for run {}: {}",
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(readError), MAX_DIAGNOSTIC_CHARS));
            return;
        }
        // Durable row is absent: never fabricate local FAILED; end observation with C0409.
        JaException unknown = JaException.runAdmissionOutcomeUnknown(
                "Durable run record not found after unexpected execution failure for run '"
                        + run.runId() + "'; reconcile before retrying",
                error);
        completeExceptionallyAllObservers(run.runKey(), unknown, run);
    }

    /** Returns true when a failure happened strictly before side effects and may be retried safely. */
    private boolean shouldScheduleInitFailureRetry(
            ExecutionSegment segment, RunState durableState, Throwable error) {
        if (segment == null
                || segment.isInitializationCompleted()
                || !deps.acceptsNewWork().getAsBoolean()) {
            return false;
        }
        if (durableState != null
                && durableState != RunState.ACCEPTED
                && durableState != RunState.RUNNING
                && durableState != RunState.CANCEL_REQUESTED) {
            return false;
        }
        return isTransientInitializationFailure(error);
    }

    /** Classifies transient pre-side-effect errors while excluding programming or conflict errors. */
    private static boolean isTransientInitializationFailure(Throwable error) {
        if (error == null || error instanceof Error) {
            return false;
        }
        if (error instanceof SessionStorageException) {
            return true;
        }
        if (error instanceof JaException ja) {
            Throwable cause = ja.getCause();
            return cause instanceof RuntimeException runtimeCause
                    && isRetryableRuntimeCause(runtimeCause);
        }
        return error instanceof RuntimeException runtimeError && isRetryableRuntimeCause(runtimeError);
    }

    /** Excludes deterministic invalid-state, invalid-argument, missing-row, and conflict failures. */
    private static boolean isRetryableRuntimeCause(RuntimeException cause) {
        return !(cause instanceof IllegalArgumentException)
                && !(cause instanceof IllegalStateException)
                && !(cause instanceof NullPointerException)
                && !(cause instanceof SessionNotFoundException)
                && !(cause instanceof SessionConflictException);
    }

    /** Schedules a bounded backoff retry after segment exit for a transient initialization failure. */
    private void scheduleSegmentInitRetry(
            ExecutionSegment segment, RunKey runKey, Throwable error) {
        int attempt;
        synchronized (stateLock) {
            if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                return;
            }
            attempt = initFailureRetryCounts.getOrDefault(runKey.runId(), 0);
            if (attempt >= MAX_INIT_FAILURE_RETRIES) {
                initFailureRetryCounts.remove(runKey.runId());
                LOGGER.warn(
                        "Segment initialization retry exhausted ({}) for run {}: {}",
                        MAX_INIT_FAILURE_RETRIES,
                        runKey.runId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(
                                extractMessage(error), MAX_DIAGNOSTIC_CHARS));
                return;
            }
            initFailureRetryCounts.put(runKey.runId(), attempt + 1);
        }
        long delayMillis = Math.min(
                INIT_FAILURE_RETRY_MAX_MILLIS,
                INIT_FAILURE_RETRY_BASE_MILLIS << Math.min(attempt, 5));
        LOGGER.debug(
                "Scheduling initialization retry for run {} (attempt {}/{}) in {}ms: {}",
                runKey.runId(),
                attempt + 1,
                MAX_INIT_FAILURE_RETRIES,
                delayMillis,
                SensitiveDataSanitizer.sanitizeDiagnostic(
                        extractMessage(error), MAX_DIAGNOSTIC_CHARS));
        segment.afterExit(() -> {
            if (deps.acceptsNewWork().getAsBoolean()) {
                deps.pendingResumeScheduler().scheduleRetry(runKey, delayMillis);
            }
        });
    }

    /** Completes a run from its actual durable terminal record when already terminal on store. */
    private void reconcileOrCompleteTerminal(DefaultAgentRun<?> run, Throwable error) {
        try {
            Optional<StoredRun> storedOpt = deps.runStore().findRun(run.runKey());
            if (storedOpt.isPresent() && storedOpt.get().state().isTerminal()) {
                completeFromStoredTerminal(run, storedOpt.get(), extractMessage(error));
                return;
            }
        } catch (RuntimeException readError) {
            retainReconcilableOrFailForShutdown(run);
            LOGGER.debug(
                    "Failed loading already-terminal run {} after dispatch failure: {}",
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(readError), MAX_DIAGNOSTIC_CHARS));
            return;
        }
        retainReconcilableOrFailForShutdown(run);
    }

    /**
     * Retains a non-terminal handle for reconciliation, or immediately settles it with {@code C0409}
     * if session shutdown has already started.
     */
    private boolean retainReconcilableOrFailForShutdown(DefaultAgentRun<?> run) {
        boolean settleForShutdown;
        synchronized (stateLock) {
            if (closingOrClosed || lifecycle.isClosed()) {
                settleForShutdown = true;
            } else {
                settleForShutdown = false;
                reconcilableRunsById.put(run.runId(), run);
                registerObserverLocked(run);
            }
        }
        if (settleForShutdown) {
            run.failObservation(shutdownObservationError());
        }
        return settleForShutdown;
    }

    /** Returns whether {@code originatingSegment} no longer owns execution for {@code runId}. */
    private boolean isSegmentSuperseded(String runId, ExecutionSegment originatingSegment) {
        if (originatingSegment == null) {
            return false;
        }
        synchronized (stateLock) {
            return latestPublishedSegmentByRunId.get(runId) != originatingSegment
                    || (activeRun != null
                            && activeRun.runId().equals(runId)
                            && activeSegment != null
                            && activeSegment != originatingSegment);
        }
    }

    /**
     * Durably finalizes cancellation when {@link RunEngine#advance} returned before completing a
     * handle (for example cancelled while blocked on execution admission or during
     * {@code PrepareToolBatch}).
     */
    private void finalizePreAdmissionCancel(DefaultAgentRun<?> run, ExecutionSegment originatingSegment) {
        if (isSegmentSuperseded(run.runId(), originatingSegment)) {
            return;
        }
        String safeReason = normalizeAbortReason(run.cancellation().reason());
        Optional<StoredRun> storedOpt = deps.runStore().findRun(run.runKey());
        if (storedOpt.isEmpty()) {
            // Durable row is absent: never fabricate local CANCELLED; end observation with C0409.
            JaException unknown = JaException.runAdmissionOutcomeUnknown(
                    "Durable run record not found while finalizing cancellation for run '"
                            + run.runId() + "'; reconcile before retrying",
                    null);
            completeExceptionallyAllObservers(run.runKey(), unknown, run);
            return;
        }
        StoredRun stored = storedOpt.get();
        if (stored.state().isTerminal()) {
            completeFromStoredTerminal(run, stored, safeReason);
            return;
        }
        if (stored.state() == RunState.OUTCOME_UNKNOWN) {
            if (!run.isShutdownRequested() && stored.cancellation() == null) {
                try {
                    CancelResult requested = deps.runStore().requestCancel(new CancelRequest(
                            run.runKey(),
                            "abort:" + run.runId(),
                            "user:abort",
                            safeReason));
                    if (requested.terminal()) {
                        deps.runStore().findRun(run.runKey())
                                .filter(terminal -> terminal.state().isTerminal())
                                .ifPresent(terminal -> completeFromStoredTerminal(run, terminal, safeReason));
                        return;
                    }
                    Optional<StoredRun> latest = deps.runStore().findRun(run.runKey());
                    if (latest.isPresent()) {
                        stored = latest.get();
                        if (stored.state().isTerminal()) {
                            completeFromStoredTerminal(run, stored, safeReason);
                            return;
                        }
                        if (stored.state() != RunState.OUTCOME_UNKNOWN) {
                            commitDurableAbort(run, safeReason, false, originatingSegment);
                            return;
                        }
                    }
                } catch (RuntimeException error) {
                    LOGGER.warn(
                            "Failed to preserve cancel intent for outcome-unknown run {}: {}",
                            run.runId(),
                            SensitiveDataSanitizer.sanitizeDiagnostic(
                                    extractMessage(error), MAX_DIAGNOSTIC_CHARS));
                }
            }
            transitionHandleToOutcomeUnknown(run);
            return;
        }
        if (run.isShutdownRequested()
                || (stored.state() == RunState.SUSPENDED
                        && (lifecycle.isClosing() || lifecycle.isClosed()))) {
            return;
        }
        try {
            commitDurableAbort(run, safeReason, false, originatingSegment);
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.RUN_OUTCOME_UNKNOWN) {
                LOGGER.warn(
                        "Refused pre-admission cancel for run {} due to unresolved side effect: {}",
                        run.runId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(
                                extractMessage(error), MAX_DIAGNOSTIC_CHARS));
                return;
            }
            throw error;
        }
    }

    /** Computes a stable request fingerprint over caller compaction semantics for replay checks. */
    private static String compactionRequestFingerprint(CompactionRequest request) {
        String instructions = request.customInstructions() == null ? "" : request.customInstructions();
        return sha256Hex((request.trigger().name() + "|" + instructions).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Resolves a replayed manual compaction operation strictly from durable state with zero
     * provider calls, waiting boundedly against the remaining {@code absoluteDeadline} only when
     * the owning attempt is still in progress.
     */
    private CompactionOutcome resolveReplayedManualCompaction(
            StoredRun initialStored,
            String callerOperationKey,
            Instant absoluteDeadline,
            CancellationToken cancellation) {
        StoredRun stored = initialStored;
        boolean hasCompactionMeta = isManualCompactionMetadata(stored.terminalResultJson());
        if (!hasCompactionMeta) {
            if (stored.finalEntryId() == null) {
                throw new SessionConflictException(
                        key.sessionId(),
                        "Operation key '" + callerOperationKey
                                + "' is already bound to a non-compaction run");
            }
            SessionTree tree = deps.sessionStore().readTree(key);
            Optional<SessionEntry> entryOpt = tree.findEntry(stored.finalEntryId());
            if (entryOpt.isEmpty() || entryOpt.get().type() != EntryType.COMPACTION) {
                throw new SessionConflictException(
                        key.sessionId(),
                        "Operation key '" + callerOperationKey
                                + "' is already bound to a non-compaction run");
            }
        }
        if (!stored.state().isTerminal()) {
            // Recompute remaining budget immediately before waiting so earlier stages shrink the cap.
            Duration remaining = remainingDuration(absoluteDeadline, deps.clock().instant());
            if (remaining != null && (remaining.isZero() || remaining.isNegative())) {
                throw JaException.runAdmissionOutcomeUnknown(
                        "Manual compaction run '" + stored.runId()
                                + "' is still " + stored.state() + "; reconcile before retrying",
                        null);
            }
            Duration maxWait = remaining != null && remaining.compareTo(COMPACTION_REPLAY_WAIT_CAP) < 0
                    ? remaining
                    : COMPACTION_REPLAY_WAIT_CAP;
            long deadlineNanos = System.nanoTime() + Math.max(0L, safeToNanos(maxWait));
            while (!stored.state().isTerminal()) {
                if (cancellation.isCancelled()) {
                    throw JaException.cancelled(normalizeAbortReason(cancellation.reason()));
                }
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    throw JaException.runAdmissionOutcomeUnknown(
                            "Manual compaction run '" + stored.runId()
                                    + "' is still " + stored.state() + "; reconcile before retrying",
                            null);
                }
                long sleepMillis = Math.min(
                        COMPACTION_REPLAY_POLL_MILLIS,
                        Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
                try {
                    Thread.sleep(sleepMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw JaException.cancelled(
                            "Interrupted while waiting for manual compaction outcome", interrupted);
                }
                stored = deps.runStore().findRun(stored.key())
                        .orElseThrow(() -> JaException.runAdmissionOutcomeUnknown(
                                "Manual compaction run '" + initialStored.runId()
                                        + "' disappeared while awaiting completion",
                                null));
            }
        }
        JsonObject meta = isManualCompactionMetadata(stored.terminalResultJson())
                ? stored.terminalResultJson()
                : null;
        boolean deadlineExceeded = meta != null && optionalJsonBoolean(meta, "deadlineExceeded");
        String status = meta != null ? optionalJsonString(meta, "status") : null;
        String reason = meta != null ? optionalJsonString(meta, "reason") : null;
        Usage usage = stored.accounting().consumedUsage();
        if (deadlineExceeded || JaErrorCode.BUDGET_EXCEEDED.code().equals(stored.errorCode())) {
            String message = reason != null
                    ? reason
                    : (stored.errorMessage() != null
                            ? stored.errorMessage()
                            : "Manual compaction exceeded budget deadline");
            throw JaException.budgetExceeded(message);
        }
        Duration activeDuration = stored.accounting().activeDuration() == null
                ? Duration.ZERO
                : stored.accounting().activeDuration();
        if ("APPLIED".equals(status) || (status == null && stored.finalEntryId() != null)) {
            if (stored.finalEntryId() == null) {
                throw JaException.runAdmissionOutcomeUnknown(
                        "Manual compaction run '" + stored.runId()
                                + "' reports APPLIED without a compaction entry",
                        null);
            }
            SessionTree tree = deps.sessionStore().readTree(key);
            Optional<SessionEntry> entryOpt = tree.findEntry(stored.finalEntryId());
            if (entryOpt.isEmpty()) {
                throw JaException.runAdmissionOutcomeUnknown(
                        "Manual compaction entry '" + stored.finalEntryId() + "' is missing",
                        null);
            }
            SessionEntry entry = entryOpt.get();
            if (entry.type() != EntryType.COMPACTION) {
                throw new SessionConflictException(
                        key.sessionId(),
                        "Operation key '" + callerOperationKey
                                + "' is already bound to a non-compaction run");
            }
            CompactionPayload payload = CompactionPayload.fromJson(entry.payload());
            return CompactionOutcome.applied(payload, usage, activeDuration);
        }
        if ("SKIPPED".equals(status)) {
            return CompactionOutcome.skipped(reason, usage, activeDuration);
        }
        if ("CANCELLED".equals(status) || stored.state() == RunState.CANCELLED) {
            String message = reason != null
                    ? reason
                    : (stored.errorMessage() != null
                            ? stored.errorMessage()
                            : "Manual compaction cancelled");
            return CompactionOutcome.cancelled(message, usage, activeDuration);
        }
        if ("FAILED".equals(status) || stored.state() == RunState.FAILED) {
            String message = reason != null
                    ? reason
                    : (stored.errorMessage() != null
                            ? stored.errorMessage()
                            : "Manual compaction failed");
            return CompactionOutcome.failed(message, usage, activeDuration);
        }
        throw JaException.runAdmissionOutcomeUnknown(
                "Manual compaction run '" + stored.runId()
                        + "' terminated with unrecognized status '" + status
                        + "' (state=" + stored.state() + ")",
                null);
    }

    /** Encodes the canonical durable metadata JSON persisted on manual compaction runs. */
    private static JsonObject encodeManualCompactionMetadata(
            CompactionTrigger trigger, String status, String reason, boolean deadlineExceeded) {
        JsonObject.Builder builder = JsonObject.builder()
                .put("kind", MANUAL_COMPACTION_KIND)
                .put("trigger", trigger.name())
                .put("status", status);
        if (reason == null || reason.isBlank()) {
            builder.putNull("reason");
        } else {
            builder.put("reason", SensitiveDataSanitizer.sanitizeDiagnostic(reason, MAX_DIAGNOSTIC_CHARS));
        }
        builder.put("deadlineExceeded", deadlineExceeded);
        return builder.build();
    }

    /** Returns {@code true} only when {@code json} bears the canonical manual compaction marker. */
    private static boolean isManualCompactionMetadata(JsonObject json) {
        return json != null && MANUAL_COMPACTION_KIND.equals(optionalJsonString(json, "kind"));
    }

    /** Reads an optional string field without failing on unexpected JSON value types. */
    private static String optionalJsonString(JsonObject json, String field) {
        JsonValue value = json.get(field);
        return value instanceof JsonString string ? string.value() : null;
    }

    /** Reads an optional boolean field without failing on unexpected JSON value types. */
    private static boolean optionalJsonBoolean(JsonObject json, String field) {
        JsonValue value = json.get(field);
        return value instanceof JsonBoolean bool && bool.value();
    }

    /** Converts a duration to nanoseconds without overflowing {@code long}. */
    private static long safeToNanos(Duration duration) {
        try {
            return duration.toNanos();
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * Computes the single absolute deadline governing a manual compaction attempt by picking the
     * earlier of {@link RunBudget#deadline()} and {@code startedAt + maxActiveDuration()}.
     */
    private static Instant computeAbsoluteDeadline(RunBudget budget, Instant startedAt) {
        if (budget == null) {
            return null;
        }
        Instant deadline = budget.deadline();
        Instant activeLimit = null;
        if (budget.maxActiveDuration() != null) {
            try {
                activeLimit = startedAt.plus(budget.maxActiveDuration());
            } catch (ArithmeticException | java.time.DateTimeException overflow) {
                activeLimit = null;
            }
        }
        if (deadline == null) {
            return activeLimit;
        }
        if (activeLimit == null) {
            return deadline;
        }
        return activeLimit.isBefore(deadline) ? activeLimit : deadline;
    }

    /** Returns remaining duration until {@code absoluteDeadline}, or {@code null} when uncapped. */
    private static Duration remainingDuration(Instant absoluteDeadline, Instant now) {
        return absoluteDeadline == null ? null : Duration.between(now, absoluteDeadline);
    }

    /** Fails fast with {@code BUDGET_EXCEEDED} when {@code absoluteDeadline} has elapsed. */
    private static void checkCompactionDeadline(Instant absoluteDeadline, Instant now) {
        if (absoluteDeadline != null && !absoluteDeadline.isAfter(now)) {
            throw JaException.budgetExceeded("Manual compaction exceeded budget deadline");
        }
    }

    /** Returns {@code true} when runtime or session shutdown interrupted this compaction attempt. */
    private boolean isCompactShutdownTriggered(AtomicBoolean compactShutdown) {
        if (compactShutdown.get()) {
            return true;
        }
        synchronized (stateLock) {
            return closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed();
        }
    }

    /** Creates the standard {@code C0409} error thrown when shutdown interrupts active compaction. */
    private static JaException compactionShutdownOutcomeUnknown(Throwable cause) {
        return JaException.runAdmissionOutcomeUnknown(
                "Runtime shut down during manual compaction; recover or query durable state",
                cause);
    }

    /** Schedules an active total-deadline timer cancelling manual compaction summary streams. */
    private ScheduledFuture<?> scheduleCompactionDeadline(
            Duration remaining, AtomicBoolean deadlineFired, CancellationTokenSource cancellation) {
        if (remaining == null || deps.compactionDeadlineScheduler() == null) {
            return null;
        }
        long delayNanos;
        try {
            delayNanos = remaining.toNanos();
        } catch (ArithmeticException overflow) {
            return null;
        }
        try {
            return deps.compactionDeadlineScheduler().schedule(
                    () -> {
                        deadlineFired.set(true);
                        cancellation.cancel("Manual compaction exceeded budget deadline");
                    },
                    Math.max(1L, delayNanos),
                    TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException ignored) {
            return null;
        }
    }

    /**
     * Snapshots budget accounting for a manual compaction exit, flagging unknown usage whenever an
     * unclosed reservation or deadline interruption prevented exact settlement.
     */
    private static RunAccounting snapshotCompactionAccounting(
            BudgetTracker budgetTracker,
            Duration elapsed,
            int modelCallsBefore,
            boolean deadlineFired) {
        RunAccounting accounting = budgetTracker.snapshot(elapsed);
        if (accounting.reservedUsage().totalTokens() > 0L) {
            return accounting.withUnknownUsage();
        }
        if (deadlineFired
                && !accounting.unknownUsagePresent()
                && accounting.modelCalls() == modelCallsBefore
                && accounting.consumedUsage().totalTokens() == 0L) {
            return accounting.withUnknownUsage();
        }
        return accounting;
    }

    /** Finalizes a manual compaction run while attaching any secondary finish failure as suppressed. */
    private void finishManualCompactionSuppressingSecondary(
            CommitResult started,
            RunCheckpoint startCheckpoint,
            CompactionRequest request,
            CompactionPayload payload,
            CompactionOutcome outcome,
            RunAccounting accounting,
            boolean deadlineExceeded,
            ExecutionFence activeFence,
            Throwable primaryError) {
        try {
            finishManualCompactionAttempt(
                    started,
                    startCheckpoint,
                    request,
                    payload,
                    outcome,
                    accounting,
                    deadlineExceeded,
                    activeFence);
        } catch (SessionConflictException conflict) {
            conflict.addSuppressed(primaryError);
            throw JaException.runAdmissionOutcomeUnknown(
                    "Manual compaction lease lost before finalization commit; reconcile before retrying",
                    conflict);
        } catch (RuntimeException finishError) {
            primaryError.addSuppressed(finishError);
        }
    }

    /**
     * Finalizes a previously reserved manual compaction run. Only applied compactions append a
     * {@link SessionEntry#compaction} boundary inside {@link RunCommit.FinishRun}; every other
     * exit path commits an empty batch with exact accounting and canonical metadata.
     */
    private void finishManualCompactionAttempt(
            CommitResult started,
            RunCheckpoint startCheckpoint,
            CompactionRequest request,
            CompactionPayload payload,
            CompactionOutcome outcome,
            RunAccounting accounting,
            boolean deadlineExceeded,
            ExecutionFence activeFence) {
        RunAccounting effectiveAccounting = accounting == null ? RunAccounting.ZERO : accounting;
        StoredRun active = started.run();
        RunKey compactionRunKey = active.key();
        SessionSnapshot currentSession = started.session();
        ExecutionFence effectiveFence = activeFence != null ? activeFence : active.fence();
        Instant finishTime = deps.clock().instant();
        boolean applied = payload != null;
        EntryBatch entryBatch;
        String compactionEntryId;
        if (applied) {
            compactionEntryId = UUID.randomUUID().toString();
            SessionEntry entry = SessionEntry.compaction(
                    compactionEntryId,
                    sessionId(),
                    currentSession.tipEntryId(),
                    Math.addExact(currentSession.version(), 1L),
                    payload,
                    finishTime);
            entryBatch = EntryBatch.single(entry);
        } else {
            compactionEntryId = null;
            entryBatch = EntryBatch.of(List.of());
        }
        CompactionStatus effectiveStatus = deadlineExceeded
                ? CompactionStatus.FAILED
                : outcome.status();
        RunState terminalState;
        String errorCode = null;
        String errorMessage = null;
        String metadataReason;
        if (deadlineExceeded) {
            terminalState = RunState.FAILED;
            errorCode = JaErrorCode.BUDGET_EXCEEDED.code();
            errorMessage = "Manual compaction exceeded budget deadline";
            metadataReason = errorMessage;
        } else if (effectiveStatus == CompactionStatus.FAILED) {
            terminalState = RunState.FAILED;
            errorCode = JaErrorCode.INTERNAL_ERROR.code();
            errorMessage = outcome.reason() == null
                    ? "Manual compaction failed"
                    : SensitiveDataSanitizer.sanitizeDiagnostic(outcome.reason(), MAX_DIAGNOSTIC_CHARS);
            metadataReason = errorMessage;
        } else if (effectiveStatus == CompactionStatus.CANCELLED) {
            terminalState = RunState.CANCELLED;
            errorCode = JaErrorCode.CANCELLED.code();
            errorMessage = outcome.reason() == null
                    ? "Manual compaction cancelled"
                    : SensitiveDataSanitizer.sanitizeDiagnostic(outcome.reason(), MAX_DIAGNOSTIC_CHARS);
            metadataReason = errorMessage;
        } else {
            terminalState = RunState.COMPLETED;
            metadataReason = outcome.reason();
        }
        if (terminalState == RunState.CANCELLED
                && !active.state().canTransitionTo(RunState.CANCELLED)) {
            RunCheckpoint cancelCp = buildTransitionCheckpoint(
                    compactionRunKey,
                    active,
                    startCheckpoint,
                    currentSession.tipEntryId(),
                    ExecutionPhase.FINALIZE_RUN);
            active = deps.runStore().commit(new RunCommit.AdvancePhase(
                    compactionRunKey,
                    active.revision(),
                    currentSession.tipEntryId(),
                    effectiveFence,
                    ExecutionPhase.FINALIZE_RUN,
                    RunState.CANCEL_REQUESTED,
                    cancelCp,
                    List.of())).run();
        }
        JsonObject terminalMeta = encodeManualCompactionMetadata(
                request.trigger(), effectiveStatus.name(), metadataReason, deadlineExceeded);
        JsonObject.Builder eventPayload = JsonObject.builder()
                .put("trigger", request.trigger().name())
                .put("status", effectiveStatus.name());
        if (metadataReason != null && !metadataReason.isBlank()) {
            eventPayload.put(
                    "reason",
                    SensitiveDataSanitizer.sanitizeDiagnostic(metadataReason, MAX_DIAGNOSTIC_CHARS));
        }
        if (deadlineExceeded) {
            eventPayload.put("deadlineExceeded", true);
        }
        Instant completedAt = deps.clock().instant();
        StoredRun terminal = new StoredRun(
                compactionRunKey,
                terminalState,
                ExecutionPhase.FINALIZE_RUN,
                Math.addExact(active.revision(), 1L),
                null,
                compactionEntryId,
                compactionEntryId,
                active.profile(),
                effectiveAccounting,
                null,
                null,
                null,
                null,
                0,
                errorCode,
                errorMessage,
                terminalMeta,
                active.createdAt(),
                completedAt,
                completedAt);
        deps.runStore().commit(new RunCommit.FinishRun(
                compactionRunKey,
                active.revision(),
                currentSession.tipEntryId(),
                effectiveFence,
                entryBatch,
                terminal,
                errorCode,
                errorMessage,
                terminalMeta,
                List.of(new JournalEventDraft(
                        "context.compaction_ended",
                        compactionEntryId,
                        eventPayload.build()))));
        recordCompactionEndedSafely(active, request, payload, outcome, effectiveStatus);
    }

    /** Reports manual compaction outcome metrics with non-null tags without failing finalization. */
    private void recordCompactionEndedSafely(
            StoredRun active,
            CompactionRequest request,
            CompactionPayload payload,
            CompactionOutcome outcome,
            CompactionStatus effectiveStatus) {
        try {
            String provider = active.profile().defaultModel().provider();
            if (provider == null || provider.isBlank()) {
                provider = "unknown";
            }
            String trigger = request.trigger() != null ? request.trigger().name() : "UNKNOWN";
            String status = effectiveStatus != null ? effectiveStatus.name() : "UNKNOWN";
            String summarySource = payload != null
                    && payload.details() != null
                    && payload.details().strategy() != null
                    && !payload.details().strategy().isBlank()
                    ? payload.details().strategy()
                    : "none";
            long tokensSaved = payload != null
                    ? Math.max(0L, payload.tokensBefore() - payload.tokensAfter())
                    : 0L;
            long durationMs = outcome != null && outcome.duration() != null
                    ? Math.max(0L, outcome.duration().toMillis())
                    : 0L;
            Usage usage = outcome != null && outcome.summaryUsage() != null
                    ? outcome.summaryUsage()
                    : Usage.ZERO;
            deps.operationalMetrics().recordCompactionEnded(
                    provider,
                    trigger,
                    status,
                    summarySource,
                    tokensSaved,
                    durationMs,
                    Math.max(0L, usage.inputTokens()),
                    Math.max(0L, usage.outputTokens()));
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Operational metrics compaction hook failed for session {}: {}",
                    sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
        }
    }

    /** Deferred ambiguous command consumption or boundary closure pending durable reconciliation. */
    private record PendingCommandAck(
            String runId,
            long preCommitRevision,
            int steeringCount,
            int followUpCount,
            boolean closedBoundary) {}

    /** Returns the next strictly monotonic live sequence for {@code runKey} in this runtime epoch. */
    private long nextLiveSequence(RunKey runKey) {
        return deps.liveSequenceAllocator().applyAsLong(runKey);
    }

    /** Attaches the runtime-epoch live sequence supplier and durable-terminal releaser to {@code handle}. */
    private void wireLiveSequence(DefaultAgentRun<?> handle) {
        RunKey runKey = handle.runKey();
        handle.liveSequenceHooks(
                () -> nextLiveSequence(runKey),
                () -> deps.liveSequenceReleaser().accept(runKey),
                deps.liveEnvelopePublisher());
    }

    /** Returns whether any active, suspended, reconcilable, or observer handle tracks {@code runId}. */
    private boolean hasTrackedHandleLocked(String runId) {
        if (activeRun != null && activeRun.runId().equals(runId)) {
            return true;
        }
        if (suspendedRunsById.containsKey(runId) || reconcilableRunsById.containsKey(runId)) {
            return true;
        }
        List<DefaultAgentRun<?>> registered = observersByRunId.get(runId);
        return registered != null && !registered.isEmpty();
    }

    /** Bridges run-scoped command operations to this session's state-locked queues. */
    private final class SessionRunCommandPort implements DefaultAgentRun.CommandPort {
        /** Routes steering through run identity and final-boundary validation. */
        @Override
        public void steer(String runId, UserMessage message) {
            AgentSession.this.steer(runId, message);
        }

        /** Routes follow-up through run identity and final-boundary validation. */
        @Override
        public void followUp(String runId, UserMessage message) {
            AgentSession.this.followUp(runId, message);
        }

        /** Selects exactly one permitted queue category and seals an empty final boundary. */
        @Override
        public PendingQueues drain(
                String runId,
                QueueDrainMode steeringMode,
                QueueDrainMode followUpMode,
                boolean allowFollowUp,
                boolean closeBoundaryIfEmpty) {
            return drainPendingCommandsForRun(
                    runId, steeringMode, followUpMode, allowFollowUp, closeBoundaryIfEmpty);
        }

        /** Peeks leading live commands without releasing capacity until durable commit succeeds. */
        @Override
        public PendingQueues peek(
                String runId,
                QueueDrainMode steeringMode,
                QueueDrainMode followUpMode,
                boolean allowFollowUp,
                boolean closeBoundaryIfEmpty) {
            return peekPendingCommandsForRun(
                    runId, steeringMode, followUpMode, allowFollowUp, closeBoundaryIfEmpty);
        }

        /** Consumes previously peeked head messages after durable turn persistence succeeds. */
        @Override
        public void confirmConsumed(String runId, int steeringCount, int followUpCount) {
            confirmPendingCommandsConsumedForRun(runId, steeringCount, followUpCount);
        }

        /** Reopens a closed command boundary when turn finalization fails without committing. */
        @Override
        public void reopenBoundary(String runId) {
            reopenPendingCommandBoundaryForRun(runId);
        }

        /** Records an unresolved ambiguous turn commit for reconciliation on next durable load. */
        @Override
        public void deferAck(
                String runId,
                long preCommitRevision,
                int steeringCount,
                int followUpCount,
                boolean closedBoundary) {
            deferPendingCommandAckForRun(
                    runId, preCommitRevision, steeringCount, followUpCount, closedBoundary);
        }

        /** Reconciles any deferred ambiguous command acknowledgement against durable revision. */
        @Override
        public void reconcileAck(String runId, long durableRevision, boolean terminal) {
            reconcilePendingCommandAckForRun(runId, durableRevision, terminal);
        }
    }

    /** Creates a live typed run handle wired to session queues, tool catalog, prompt framing, and callbacks. */
    private <T> DefaultAgentRun<T> createLiveRun(
            RunKey runKey,
            RunState initialState,
            CancellationToken cancellation,
            OutputContract<T> outputContract,
            RunProfile profile,
            Integer maxTokens,
            Double temperature) {
        CancellationTokenSource cancellationSource =
                cancellation instanceof CancellationTokenSource source
                        ? source
                        : new CancellationTokenSource();
        String effectiveSystemPrompt = effectiveSystemPrompt(profile);
        Supplier<List<PromptSection>> promptSectionsSupplier = () -> resolvePromptSections(profile);
        DefaultAgentRun<T> created = new DefaultAgentRun<>(
                runKey,
                initialState,
                deps.liveEventChannel(),
                deps.streamEpoch(),
                deps.clock(),
                cancellationSource,
                outputContract,
                deps.toolCatalogSupplier(),
                effectiveSystemPrompt,
                promptSectionsSupplier,
                () -> deps.turnCatalogSnapshotSupplier().apply(profile),
                contextManager,
                maxTokens,
                temperature,
                steeringQueue::drain,
                followUpQueue::drain,
                this::abortHandle,
                this::onRunParked,
                this::onRunTerminal,
                deps.middlewares());
        created.commandPort(runCommandPort);
        wireLiveSequence(created);
        return created;
    }

    /**
     * Reuses a pinned live suspended run handle so callers awaiting the original
     * {@code AgentRun.result()} and live event stream continue receiving resumed updates seamlessly.
     *
     * <p>When a fresh execution handle must be created (for example, local recovery while a replay
     * handle exists, or finalizing an already-cancelled {@code OUTCOME_UNKNOWN} handle), existing
     * handles stay registered in {@link #observersByRunId} so every caller completes with the exact
     * same durable terminal {@link AgentResult}.
     */
    private DefaultAgentRun<?> reuseOrCreateLiveRun(
            StoredRun stored, CancellationToken permitCancellation) {
        ResolvedRunProfile resolvedProfile = resolvedProfileFor(stored.profile());
        DefaultAgentRun<?> existing;
        synchronized (stateLock) {
            existing = suspendedRunsById.remove(stored.runId());
            if (existing == null) {
                DefaultAgentRun<?> candidate = reconcilableRunsById.get(stored.runId());
                if (candidate != null && !candidate.isRestoredSnapshot()) {
                    existing = reconcilableRunsById.remove(stored.runId());
                }
            }
            if (existing != null && !existing.state().isTerminal()) {
                registerObserverLocked(existing);
            }
        }
        if (existing != null
                && !existing.state().isTerminal()
                && !existing.cancellation().isCancelled()) {
            DefaultAgentRun<?> reused = existing;
            reused.resolvedProfile(resolvedProfile);
            permitCancellation.onCancel(
                    () -> reused.cancellationSource().cancel(permitCancellation.reason()));
            return reused;
        }
        OutputContract<?> contract = resolveEffectiveContract(stored);
        RunProfile profile = resolvedProfile.definition();
        Integer effectiveMaxTokens = stored.profile().maxTokens() != null
                ? stored.profile().maxTokens()
                : deps.maxTokens();
        Double effectiveTemperature = stored.profile().temperature() != null
                ? stored.profile().temperature()
                : deps.temperature();
        DefaultAgentRun<?> fresh = createWildcardRun(
                stored.key(),
                RunState.RUNNING,
                permitCancellation,
                contract,
                profile,
                effectiveMaxTokens,
                effectiveTemperature);
        fresh.resolvedProfile(resolvedProfile);
        synchronized (stateLock) {
            registerObserverLocked(fresh);
        }
        return fresh;
    }

    /** Bridges wildcard output contract capture cleanly into {@link #createLiveRun}. */
    private DefaultAgentRun<?> createWildcardRun(
            RunKey runKey,
            RunState initialState,
            CancellationToken cancellation,
            OutputContract<?> contract,
            RunProfile profile,
            Integer maxTokens,
            Double temperature) {
        return createLiveRun(runKey, initialState, cancellation, contract, profile, maxTokens, temperature);
    }

    /** Resolves the registered contract first, then an exact runtime-local contract pinned to a handle. */
    private OutputContract<?> resolveEffectiveContract(StoredRun stored) {
        OutputContract<?> registered = resolveRegisteredContract(stored);
        if (registered != null || stored.outputContractId() == null) {
            return registered;
        }
        return findPinnedOutputContract(stored.key(), stored.outputContractId())
                .filter(contract -> Objects.equals(
                        contract.fingerprint(), stored.outputContractFingerprint()))
                .orElse(null);
    }

    /** Selects the profile's system prompt when non-blank, otherwise inheriting the runtime default. */
    private String effectiveSystemPrompt(RunProfile profile) {
        if (profile != null && !profile.systemPrompt().isBlank()) {
            return profile.systemPrompt();
        }
        return deps.systemPrompt();
    }

    /**
     * Merges runtime base and profile prompt sections keyed by name before overlaying the latest
     * atomic extension snapshot so auto-synthesized default profiles never trigger duplicate errors.
     */
    private List<PromptSection> resolvePromptSections(RunProfile profile) {
        Map<String, PromptSection> merged = new LinkedHashMap<>();
        for (PromptSection section : deps.basePromptSections()) {
            merged.put(section.name(), section);
        }
        if (profile != null) {
            for (PromptSection section : profile.promptSections()) {
                merged.put(section.name(), section);
            }
        }
        return deps.promptSectionsResolver().apply(List.copyOf(merged.values()));
    }

    /** Updates active/suspended tracking when an execution segment leaves its worker thread. */
    private void onSegmentExited(DefaultAgentRun<?> run, ExecutionSegment segment) {
        SessionLifecycle.SessionPermit permit = segment.sessionPermit();
        SessionLifecycle.SessionPermit toRelease = null;
        boolean terminal;
        boolean observationFailed;
        boolean shuttingDown = lifecycle.isClosing() || lifecycle.isClosed();
        synchronized (stateLock) {
            if (activeRun == run && activePermit != permit) {
                // A newer execution segment already resumed this handle; leave its state intact.
                return;
            }
            ExecutionSegment latestSegment = latestPublishedSegmentByRunId.get(run.runId());
            if (latestSegment != null && latestSegment != segment) {
                return;
            }
            boolean ownsCommandQueues = activeRun == run;
            observationFailed = run.isObservationFailed();
            terminal = run.state().isTerminal();
            boolean deferredTerminal = run.isTerminalPublicationPending();
            if ((terminal || observationFailed || deferredTerminal) && ownsCommandQueues) {
                finishRunCommandQueuesLocked(run.runId());
            }
            if (activeRun == run && activePermit == permit) {
                toRelease = detachActivePermitLocked(run);
            }
            if (observationFailed) {
                if (suspendedRunsById.get(run.runId()) == run) {
                    suspendedRunsById.remove(run.runId());
                }
                if (reconcilableRunsById.get(run.runId()) == run) {
                    reconcilableRunsById.remove(run.runId());
                }
                List<DefaultAgentRun<?>> registered = observersByRunId.get(run.runId());
                if (registered != null) {
                    registered.removeIf(observer -> observer == run);
                    if (registered.isEmpty()) {
                        observersByRunId.remove(run.runId());
                    }
                }
                if (!hasTrackedHandleLocked(run.runId())) {
                    pendingSignals.remove(run.runId());
                    pendingAbortReasons.remove(run.runId());
                    initFailureRetryCounts.remove(run.runId());
                    carriedCompactionAccounting.remove(run.runId());
                    latestPublishedSegmentByRunId.remove(run.runId());
                }
            } else if (terminal || deferredTerminal) {
                suspendedRunsById.remove(run.runId());
                reconcilableRunsById.remove(run.runId());
                pendingSignals.remove(run.runId());
                pendingAbortReasons.remove(run.runId());
                initFailureRetryCounts.remove(run.runId());
                carriedCompactionAccounting.remove(run.runId());
                latestPublishedSegmentByRunId.remove(run.runId());
                if (terminal && run.terminalResult() != null) {
                    cacheTerminalLocked(run);
                }
            } else if (!shuttingDown && !closingOrClosed) {
                if (run.state() == RunState.SUSPENDED || run.state() == RunState.OUTCOME_UNKNOWN) {
                    suspendedRunsById.put(run.runId(), run);
                    reconcilableRunsById.remove(run.runId());
                } else {
                    // Retain non-terminal fence-loss / ownership-transfer handles so reconciliation
                    // converges them once the new owner reaches a durable terminal state.
                    reconcilableRunsById.put(run.runId(), run);
                }
                registerObserverLocked(run);
                if (segment.carriedAccounting() != null) {
                    carriedCompactionAccounting.put(
                            run.runId(),
                            ExecutionSegment.mergeCarriedAccounting(
                                    carriedCompactionAccounting.get(run.runId()),
                                    segment.carriedAccounting()));
                } else if (segment.isCarriedAccountingPersisted()) {
                    carriedCompactionAccounting.remove(run.runId());
                }
            }
            if (!terminal && !observationFailed && run.consumePendingCancelWhileParking()) {
                markPendingSignalLocked(run.runId(), PendingSignal.ABORT_AFTER_PARK);
                pendingAbortReasons.putIfAbsent(
                        run.runId(), normalizeAbortReason(run.cancellation().reason()));
            }
        }
        if (toRelease != null) {
            toRelease.close();
        }
        if (terminal || observationFailed) {
            if (toRelease != null) {
                drainPendingSignalsAfterPermitRelease();
            }
            deps.admissionController().releaseRun(run.runKey());
            return;
        }
        drainAndDispatchPendingSignals(run, permit);
        if (toRelease != null) {
            drainPendingSignalsAfterPermitRelease();
        }
        if (!shuttingDown
                && !closingOrClosed
                && segment.isLeaseReacquireRequested()
                && deps.acceptsNewWork().getAsBoolean()) {
            scheduleLeaseReacquireAfterExit(segment, run.runKey());
        }
    }

    /** Schedules bounded reacquisition after a segment exited due to local lease expiry or loss. */
    private void scheduleLeaseReacquireAfterExit(ExecutionSegment segment, RunKey runKey) {
        int attempt;
        synchronized (stateLock) {
            if (closingOrClosed || lifecycle.isClosing() || lifecycle.isClosed()) {
                return;
            }
            if (segment.hasDurableProgressCommitted()) {
                initFailureRetryCounts.remove(runKey.runId());
            }
            attempt = initFailureRetryCounts.getOrDefault(runKey.runId(), 0);
            if (attempt >= MAX_INIT_FAILURE_RETRIES) {
                initFailureRetryCounts.remove(runKey.runId());
                LOGGER.warn(
                        "Lease reacquisition retry exhausted ({}) for run {}",
                        MAX_INIT_FAILURE_RETRIES,
                        runKey.runId());
                return;
            }
            initFailureRetryCounts.put(runKey.runId(), attempt + 1);
        }
        long delayMillis = Math.min(
                INIT_FAILURE_RETRY_MAX_MILLIS,
                INIT_FAILURE_RETRY_BASE_MILLIS << Math.min(attempt, 5));
        segment.afterExit(() -> {
            if (deps.acceptsNewWork().getAsBoolean()) {
                reconcileAndScheduleLeaseReacquire(runKey, delayMillis);
            }
        });
    }

    /** Re-checks durable ownership before retrying an expired-lease segment so peers are respected. */
    private void reconcileAndScheduleLeaseReacquire(RunKey runKey, long delayMillis) {
        try {
            Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
            if (storedOpt.isEmpty()) {
                synchronized (stateLock) {
                    initFailureRetryCounts.remove(runKey.runId());
                }
                return;
            }
            StoredRun stored = storedOpt.get();
            if (stored.state().isTerminal()
                    || stored.state() == RunState.SUSPENDED
                    || stored.state() == RunState.OUTCOME_UNKNOWN) {
                synchronized (stateLock) {
                    initFailureRetryCounts.remove(runKey.runId());
                }
                return;
            }
            if (stored.fence() != null
                    && !stored.fence().isExpiredAt(deps.clock().instant())
                    && !deps.instanceId().equals(stored.fence().ownerId())) {
                synchronized (stateLock) {
                    initFailureRetryCounts.remove(runKey.runId());
                }
                return;
            }
        } catch (RuntimeException readError) {
            LOGGER.debug(
                    "Unable to inspect durable ownership before lease reacquisition for {}: {}",
                    runKey,
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(readError), MAX_DIAGNOSTIC_CHARS));
        }
        if (deps.acceptsNewWork().getAsBoolean()) {
            deps.pendingResumeScheduler().scheduleRetry(runKey, delayMillis);
        }
    }

    /**
     * Releases the session write slot before publishing {@code SUSPENDED} or
     * {@code OUTCOME_UNKNOWN} so callers waking up on state changes never hit {@code SessionBusy}.
     * Drains any deferred wakeup signals after releasing the permit and notifies the runtime
     * post-park hook to close the park-vs-complete race for durable {@code CHILD_WAIT} suspensions.
     */
    private void onRunParked(DefaultAgentRun<?> run) {
        ExecutionSegment segmentToRelease;
        SessionLifecycle.SessionPermit toRelease;
        boolean suspended;
        boolean shuttingDown = lifecycle.isClosing() || lifecycle.isClosed();
        synchronized (stateLock) {
            segmentToRelease = activeRun == run ? activeSegment : null;
            toRelease = detachActivePermitLocked(run);
            suspended = run.state() == RunState.SUSPENDED;
            initFailureRetryCounts.remove(run.runId());
            if (!shuttingDown && !closingOrClosed && (suspended || !run.state().isTerminal())) {
                suspendedRunsById.put(run.runId(), run);
                registerObserverLocked(run);
            }
        }
        if (segmentToRelease != null) {
            segmentToRelease.releaseSessionPermit();
        } else if (toRelease != null) {
            toRelease.close();
        }
        if (segmentToRelease != null || toRelease != null) {
            drainPendingSignalsAfterPermitRelease();
        } else {
            drainAndDispatchPendingSignals(run, null);
        }
        if (suspended) {
            deps.onRunParkedCallback().accept(run.runKey());
        }
    }

    /** Moves terminal runs into the bounded LRU cache and notifies any sibling observer handles. */
    private void onRunTerminal(DefaultAgentRun<?> run) {
        SessionLifecycle.SessionPermit toRelease;
        List<DefaultAgentRun<?>> remainingObservers = null;
        AgentResult<?> terminal = run.terminalResult();
        synchronized (stateLock) {
            if (terminal == null) {
                boolean ownsActivePermit = activeRun == run;
                if (ownsActivePermit) {
                    finishRunCommandQueuesLocked(run.runId());
                }
                toRelease = detachActivePermitLocked(run);
                if (suspendedRunsById.get(run.runId()) == run) {
                    suspendedRunsById.remove(run.runId());
                }
                if (reconcilableRunsById.get(run.runId()) == run) {
                    reconcilableRunsById.remove(run.runId());
                }
                List<DefaultAgentRun<?>> registered = observersByRunId.get(run.runId());
                if (registered != null) {
                    registered.removeIf(observer -> observer == run);
                    if (registered.isEmpty()) {
                        observersByRunId.remove(run.runId());
                    }
                }
                if (!ownsActivePermit && noTrackedLiveRunsLocked()) {
                    transferDeferredCommandsLocked();
                }
                if (!hasTrackedHandleLocked(run.runId())) {
                    pendingSignals.remove(run.runId());
                    pendingAbortReasons.remove(run.runId());
                    initFailureRetryCounts.remove(run.runId());
                    carriedCompactionAccounting.remove(run.runId());
                    latestPublishedSegmentByRunId.remove(run.runId());
                }
            } else {
                boolean ownsCommandQueues = ownsCommandQueuesLocked(run.runId());
                if (ownsCommandQueues) {
                    finishRunCommandQueuesLocked(run.runId());
                }
                toRelease = detachActivePermitLocked(run);
                suspendedRunsById.remove(run.runId());
                reconcilableRunsById.remove(run.runId());
                if (!ownsCommandQueues && noTrackedLiveRunsLocked()) {
                    transferDeferredCommandsLocked();
                }
                pendingSignals.remove(run.runId());
                pendingAbortReasons.remove(run.runId());
                initFailureRetryCounts.remove(run.runId());
                carriedCompactionAccounting.remove(run.runId());
                latestPublishedSegmentByRunId.remove(run.runId());
                remainingObservers = observersByRunId.remove(run.runId());
                cacheTerminalLocked(run);
            }
        }
        if (toRelease != null) {
            toRelease.close();
            drainPendingSignalsAfterPermitRelease();
        }
        if (terminal != null) {
            deps.cancelScheduledDeadlines().accept(run.runKey());
        }
        if (terminal != null && remainingObservers != null) {
            for (DefaultAgentRun<?> observer : remainingObservers) {
                if (observer != run) {
                    observer.completeSilently(terminal);
                }
            }
        }
        deps.admissionController().releaseRun(run.runKey());
    }

    /** Records one deferred signal under {@code stateLock} for replay after permit release. */
    private void markPendingSignalLocked(String runId, PendingSignal signal) {
        pendingSignals.computeIfAbsent(runId, ignored -> EnumSet.noneOf(PendingSignal.class))
                .add(signal);
    }

    /**
     * Drains signals recorded before {@code permit.close()} completed and schedules follow-up
     * handling against authoritative store state so wake-ups and cancels are never lost.
     */
    private void drainAndDispatchPendingSignals(
            DefaultAgentRun<?> run, SessionLifecycle.SessionPermit exitedPermit) {
        EnumSet<PendingSignal> signals;
        String abortReason;
        boolean pinned = false;
        synchronized (stateLock) {
            if (exitedPermit != null && activeRun == run && activePermit != exitedPermit) {
                return;
            }
            if (run.state().isTerminal()) {
                pendingSignals.remove(run.runId());
                pendingAbortReasons.remove(run.runId());
                return;
            }
            signals = pendingSignals.remove(run.runId());
            abortReason = pendingAbortReasons.remove(run.runId());
            if (signals != null
                    && !signals.isEmpty()
                    && !closingOrClosed
                    && !lifecycle.isClosing()
                    && !lifecycle.isClosed()) {
                evictionPins++;
                pinned = true;
            }
        }
        if (!pinned) {
            return;
        }
        RunKey runKey = run.runKey();
        try {
            deps.executor().execute(() -> {
                try {
                    replayPendingSignals(runKey, signals, abortReason);
                } finally {
                    unpinForAdmission();
                }
            });
        } catch (RuntimeException error) {
            unpinForAdmission();
            LOGGER.debug(
                    "Unable to dispatch deferred signals for run {}: {}",
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
            if (signals.contains(PendingSignal.RESUME_READY)
                    && !lifecycle.isClosing()
                    && !lifecycle.isClosed()
                    && deps.acceptsNewWork().getAsBoolean()) {
                deps.pendingResumeScheduler().enqueue(runKey);
            }
        }
    }

    /** Re-reads authoritative store state and executes deferred wakeup or abort signals. */
    private void replayPendingSignals(
            RunKey runKey, EnumSet<PendingSignal> signals, String abortReason) {
        if (lifecycle.isClosing() || lifecycle.isClosed()) {
            return;
        }
        try {
            Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
            if (storedOpt.isEmpty() || storedOpt.get().state().isTerminal()) {
                return;
            }
            if (signals.contains(PendingSignal.ABORT_AFTER_PARK)) {
                abortRun(runKey.runId(), normalizeAbortReason(abortReason));
                return;
            }
            Optional<SuspensionBatch> openOpt = deps.suspensionStore().findOpen(runKey);
            if (openOpt.isPresent()) {
                SuspensionState batchState = openOpt.get().state();
                if (batchState == SuspensionState.READY) {
                    resumeReadyRun(runKey);
                    return;
                }
                if (batchState == SuspensionState.OPEN
                        && signals.contains(PendingSignal.CHECK_CHILD_WAIT)) {
                    deps.onRunParkedCallback().accept(runKey);
                    return;
                }
            }
            if (signals.contains(PendingSignal.RESUME_READY)
                    && (storedOpt.get().state() == RunState.ACCEPTED
                            || storedOpt.get().state() == RunState.SUSPENDED
                            || storedOpt.get().state() == RunState.RUNNING
                            || storedOpt.get().state() == RunState.CANCEL_REQUESTED)) {
                resumeReadyRun(runKey);
            }
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Deferred signal replay failed for run {}: {}",
                    runKey.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
            if (signals.contains(PendingSignal.RESUME_READY)
                    && !lifecycle.isClosing()
                    && !lifecycle.isClosed()
                    && deps.acceptsNewWork().getAsBoolean()) {
                deps.pendingResumeScheduler().enqueue(runKey);
            }
        }
    }

    /** Replays deferred run signals recorded while an operation held the session permit, pinned against eviction. */
    private void drainPendingSignalsAfterPermitRelease() {
        Map<String, EnumSet<PendingSignal>> snapshot;
        Map<String, String> abortReasons;
        synchronized (stateLock) {
            if (closingOrClosed
                    || lifecycle.isClosing()
                    || lifecycle.isClosed()
                    || pendingSignals.isEmpty()) {
                return;
            }
            snapshot = new LinkedHashMap<>();
            for (Map.Entry<String, EnumSet<PendingSignal>> entry : pendingSignals.entrySet()) {
                snapshot.put(entry.getKey(), EnumSet.copyOf(entry.getValue()));
            }
            pendingSignals.clear();
            abortReasons = new LinkedHashMap<>(pendingAbortReasons);
            pendingAbortReasons.clear();
            evictionPins += snapshot.size();
        }
        for (Map.Entry<String, EnumSet<PendingSignal>> entry : snapshot.entrySet()) {
            String runId = entry.getKey();
            EnumSet<PendingSignal> signals = entry.getValue();
            String abortReason = abortReasons.get(runId);
            RunKey runKey = RunKey.of(key, runId);
            try {
                deps.executor().execute(() -> {
                    try {
                        replayPendingSignals(runKey, signals, abortReason);
                    } finally {
                        unpinForAdmission();
                    }
                });
            } catch (RuntimeException error) {
                unpinForAdmission();
                LOGGER.debug(
                        "Unable to dispatch deferred signals after permit release for run {}: {}",
                        runId,
                        SensitiveDataSanitizer.sanitizeDiagnostic(
                                extractMessage(error), MAX_DIAGNOSTIC_CHARS));
                if (signals.contains(PendingSignal.RESUME_READY)
                        && !lifecycle.isClosing()
                        && !lifecycle.isClosed()
                        && deps.acceptsNewWork().getAsBoolean()) {
                    deps.pendingResumeScheduler().enqueue(runKey);
                }
            }
        }
    }

    /**
     * Returns whether {@code runId} currently owns the session's live command queues under
     * {@link #stateLock}, preventing stale observer/reconcilable handles from overwriting a newer
     * run's boundary or clearing its transferred commands.
     */
    /**
     * Transfers local command-queue ownership to {@code runId} under {@link #stateLock}, discarding
     * unconsumed run-scoped commands left by a different previous owner while preserving the same
     * run's own queues across local crash or suspension resumes.
     */
    private void activateCommandQueuesLocked(String runId) {
        if (commandQueuesOwnerRunId != null && !commandQueuesOwnerRunId.equals(runId)) {
            finishRunCommandQueuesLocked(commandQueuesOwnerRunId);
        }
        commandQueuesOwnerRunId = runId;
    }

    private boolean ownsCommandQueuesLocked(String runId) {
        return (activeRun != null && activeRun.runId().equals(runId))
                || (activeRun == null && runId.equals(commandQueuesOwnerRunId));
    }

    /** Returns whether no active, suspended, or reconcilable run remains tracked under {@link #stateLock}. */
    private boolean noTrackedLiveRunsLocked() {
        return activeRun == null && suspendedRunsById.isEmpty() && reconcilableRunsById.isEmpty();
    }

    /** Appends deferred session commands to the standalone queues in FIFO order without losing overflow items. */
    private void transferDeferredCommandsLocked() {
        transferQueueLocked(
                deferredSteeringQueue::peek,
                steeringQueue::enqueue,
                () -> deferredSteeringQueue.drain(QueueDrainMode.ONE_AT_A_TIME));
        transferQueueLocked(
                deferredFollowUpQueue::peek,
                followUpQueue::enqueue,
                () -> deferredFollowUpQueue.drain(QueueDrainMode.ONE_AT_A_TIME));
    }

    /** Moves queued items one-by-one, leaving overflow items in the source queue until space opens. */
    private void transferQueueLocked(
            Supplier<Optional<UserMessage>> peek,
            Consumer<UserMessage> enqueue,
            Runnable removeHead) {
        while (true) {
            UserMessage next = peek.get().orElse(null);
            if (next == null) {
                return;
            }
            try {
                enqueue.accept(next);
            } catch (JaException full) {
                // Preserve accepted deferred commands until standalone queue space opens.
                return;
            }
            removeHead.run();
        }
    }

    /**
     * Discards commands owned by a finished run and transfers post-boundary session commands to the
     * standalone queue for a future run.
     *
     * @param runId finished run whose unconsumed queues must be discarded
     *
     * <p>Callers hold {@link #stateLock}, preserving the same order used by enqueue and final drain.
     */
    private void finishRunCommandQueuesLocked(String runId) {
        if (runId.equals(commandQueuesFinishedRunId)) {
            return;
        }
        commandBoundaryClosedRunId = runId;
        commandQueuesFinishedRunId = runId;
        if (runId.equals(commandQueuesOwnerRunId)) {
            commandQueuesOwnerRunId = null;
        }
        if (pendingCommandAck != null && pendingCommandAck.runId().equals(runId)) {
            pendingCommandAck = null;
        }
        steeringQueue.clear();
        followUpQueue.clear();
        transferDeferredCommandsLocked();
    }

    /** Clears {@code activeRun} and returns its permit for idempotent release outside the monitor. */
    private SessionLifecycle.SessionPermit detachActivePermitLocked(DefaultAgentRun<?> run) {
        if (activeRun != run) {
            return null;
        }
        activeRun = null;
        activeSegment = null;
        SessionLifecycle.SessionPermit permit = activePermit;
        activePermit = null;
        return permit;
    }

    /** Inserts one terminal handle and evicts the least-recently-used entries past the cap. */
    private void cacheTerminalLocked(DefaultAgentRun<?> run) {
        terminalCache.put(run.runId(), run);
        Iterator<Map.Entry<String, DefaultAgentRun<?>>> iterator =
                terminalCache.entrySet().iterator();
        while (terminalCache.size() > MAX_CACHED_TERMINAL_RUNS && iterator.hasNext()) {
            iterator.next();
            iterator.remove();
        }
    }

    /**
     * Handles abort requests ensuring single terminal-commit ownership without ever borrowing
     * another instance's live lease or discarding unresolved non-SAFE side effects.
     */
    private void abortHandle(DefaultAgentRun<?> run, String reason) {
        RunKey runKey = run.runKey();
        if (run.state().isTerminal()) {
            deps.admissionController().releaseRun(runKey);
            return;
        }
        if (run.state() == RunState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "Cannot abort a run in OUTCOME_UNKNOWN; resolve it via "
                            + "resolveUnknownOutcome(TERMINATE_RUN)");
        }
        String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(
                normalizeAbortReason(reason), MAX_DIAGNOSTIC_CHARS);
        commitDurableAbort(run, safeReason, true);
    }

    /**
     * Signals a matching local executor after durable intent commit without holding the session lock.
     *
     * <p>Cancellation listeners may wake tool execution and re-enter session code, so the signal
     * must stay outside {@link #stateLock}.
     */
    private boolean cancelLocallyActiveRun(RunKey runKey, String safeReason) {
        DefaultAgentRun<?> active;
        synchronized (stateLock) {
            active = activeRun != null && activeRun.runKey().equals(runKey) ? activeRun : null;
        }
        if (active == null) {
            return false;
        }
        active.cancellationSource().cancel(safeReason);
        return true;
    }

    /**
     * Commits durable cancellation with strict fence ownership checks, claiming a fresh fence when
     * the stored fence is absent or expired, and parking ambiguous non-SAFE in-flight intents as
     * {@code OUTCOME_UNKNOWN} instead of losing side-effect accounting.
     */
    private void commitDurableAbort(
            DefaultAgentRun<?> run, String safeReason, boolean skipIfLocallyActive) {
        commitDurableAbort(run, safeReason, skipIfLocallyActive, null);
    }

    private void commitDurableAbort(
            DefaultAgentRun<?> run,
            String safeReason,
            boolean skipIfLocallyActive,
            ExecutionSegment originatingSegment) {
        RunKey runKey = run.runKey();
        String cancelOpKey = "abort:" + runKey.runId();
        try {
            // Always persist durable cancellation intent first so cross-node owners observe it
            // via RenewResult.CANCEL_REQUESTED instead of silently dropping remote abort calls.
            CancelResult cancelResult = deps.runStore().requestCancel(
                    new CancelRequest(runKey, cancelOpKey, "user:abort", safeReason));
            if (cancelResult.terminal()) {
                Optional<StoredRun> terminalOpt = deps.runStore().findRun(runKey);
                if (terminalOpt.isPresent() && terminalOpt.get().state().isTerminal()) {
                    completeFromStoredTerminal(run, terminalOpt.get(), safeReason);
                } else {
                    deps.admissionController().releaseRun(runKey);
                }
                return;
            }
            if (cancelResult.state() == RunState.OUTCOME_UNKNOWN) {
                transitionHandleToOutcomeUnknown(run);
                throw JaException.runOutcomeUnknown(
                        "Cannot abort a run in OUTCOME_UNKNOWN; resolve it via "
                                + "resolveUnknownOutcome(TERMINATE_RUN)");
            }
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.RUN_OUTCOME_UNKNOWN) {
                throw error;
            }
            LOGGER.warn(
                    "Failed to record cancel intent for run {} in session {}: {}",
                    run.runId(),
                    sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
            throw error;
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to record cancel intent for run {} in session {}: {}",
                    run.runId(),
                    sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
            throw error;
        }
        if (skipIfLocallyActive && cancelLocallyActiveRun(runKey, safeReason)) {
            return;
        }
        try {
            for (int attempt = 0; attempt < MAX_ABORT_CAS_ATTEMPTS; attempt++) {
                if (isSegmentSuperseded(runKey.runId(), originatingSegment)) {
                    return;
                }
                if (skipIfLocallyActive && cancelLocallyActiveRun(runKey, safeReason)) {
                    return;
                }
                Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
                if (storedOpt.isEmpty()) {
                    deps.admissionController().releaseRun(runKey);
                    return;
                }
                StoredRun stored = storedOpt.get();
                if (stored.state().isTerminal()) {
                    completeFromStoredTerminal(run, stored, safeReason);
                    return;
                }
                if (stored.state() == RunState.OUTCOME_UNKNOWN) {
                    transitionHandleToOutcomeUnknown(run);
                    throw JaException.runOutcomeUnknown(
                            "Cannot abort a run in OUTCOME_UNKNOWN; resolve it via "
                                    + "resolveUnknownOutcome(TERMINATE_RUN)");
                }
                Instant now = deps.clock().instant();
                ExecutionFence storedFence = stored.fence();
                if (storedFence != null
                        && !deps.instanceId().equals(storedFence.ownerId())
                        && !storedFence.isExpiredAt(now)) {
                    // Durable CancellationIntent is already persisted above; never steal another
                    // node's live lease. Its SegmentLease observes CANCEL_REQUESTED and cleans up.
                    return;
                }
                if (stored.state() == RunState.SUSPENDED) {
                    cancelSuspensionIfPresent(runKey, safeReason, now, false);
                }
                ExecutionFence effectiveFence;
                boolean claimedNow = false;
                if (storedFence == null || storedFence.isExpiredAt(now)) {
                    effectiveFence = deps.runStore()
                            .claim(runKey, deps.instanceId(), now, now.plus(deps.leaseDuration()))
                            .orElse(null);
                    if (effectiveFence == null) {
                        return;
                    }
                    claimedNow = true;
                } else {
                    if (originatingSegment != null
                            && (originatingSegment.fence() == null
                                    || !originatingSegment.fence().equals(storedFence)
                                    || isSegmentSuperseded(runKey.runId(), originatingSegment))) {
                        // A newer local segment owns the live lease; never finalize using its fence.
                        return;
                    }
                    effectiveFence = storedFence;
                }
                if (claimedNow) {
                    stored = deps.runStore().findRun(runKey).orElse(stored);
                    if (stored.state().isTerminal()) {
                        completeFromStoredTerminal(run, stored, safeReason);
                        return;
                    }
                    if (stored.state() == RunState.OUTCOME_UNKNOWN) {
                        transitionHandleToOutcomeUnknown(run);
                        throw JaException.runOutcomeUnknown(
                                "Cannot abort a run in OUTCOME_UNKNOWN; resolve it via "
                                        + "resolveUnknownOutcome(TERMINATE_RUN)");
                    }
                }
                try {
                    String tipEntryId = snapshot().tipEntryId();
                    RunCheckpoint existingCp = deps.runStore().findCheckpoint(runKey).orElse(null);
                    AbortToolContext toolContext = resolveToolCatalogOrNull(existingCp, stored);
                    ToolCatalog toolCatalog = toolContext == null
                            ? null
                            : toolContext.toolCatalog();
                    ApprovalPolicy abortApprovalPolicy = toolContext == null
                            ? null
                            : toolContext.approvalPolicy();
                    ToolIntent ambiguousIntent = findAmbiguousSideEffectIntent(
                            runKey, existingCp, toolCatalog, abortApprovalPolicy);
                    if (ambiguousIntent != null) {
                        parkAsOutcomeUnknown(
                                run,
                                stored,
                                existingCp,
                                tipEntryId,
                                effectiveFence,
                                toolCatalog,
                                abortApprovalPolicy);
                        throw JaException.runOutcomeUnknown(
                                "Cannot cancel run '" + runKey.runId()
                                        + "' while non-replay-safe tool intent '"
                                        + ambiguousIntent.intentId() + "' is "
                                        + ambiguousIntent.state()
                                        + "; resolve it via resolveUnknownOutcome(...)");
                    }
                    if (stored.state() != RunState.CANCEL_REQUESTED
                            && !stored.state().canTransitionTo(RunState.CANCELLED)
                            && stored.state().canTransitionTo(RunState.CANCEL_REQUESTED)) {
                        RunCheckpoint cancelCp = buildTransitionCheckpoint(
                                runKey,
                                stored,
                                existingCp,
                                tipEntryId,
                                ExecutionPhase.FINALIZE_RUN);
                        stored = deps.runStore().commit(new RunCommit.AdvancePhase(
                                runKey,
                                stored.revision(),
                                tipEntryId,
                                effectiveFence,
                                ExecutionPhase.FINALIZE_RUN,
                                RunState.CANCEL_REQUESTED,
                                cancelCp,
                                List.of())).run();
                    }
                    RunAccounting carriedAccounting;
                    synchronized (stateLock) {
                        if (originatingSegment != null
                                && (latestPublishedSegmentByRunId.get(runKey.runId()) != originatingSegment
                                        || (activeRun != null
                                                && activeRun.runId().equals(runKey.runId())
                                                && activeSegment != null
                                                && activeSegment != originatingSegment))) {
                            return;
                        }
                        carriedAccounting = carriedCompactionAccounting.get(runKey.runId());
                        if (activeRun != null
                                && activeRun.runId().equals(runKey.runId())
                                && activeSegment != null) {
                            RunAccounting segCarried = activeSegment.carriedAccounting() != null
                                    ? activeSegment.carriedAccounting()
                                    : activeSegment.seededInitialAccounting();
                            carriedAccounting = ExecutionSegment.mergeCarriedAccounting(
                                    carriedAccounting, segCarried);
                        }
                    }
                    RunAccounting finalAccounting = ExecutionSegment.mergeCarriedAccounting(
                            stored.accounting(), carriedAccounting);
                    StoredRun terminal = new StoredRun(
                            runKey,
                            RunState.CANCELLED,
                            ExecutionPhase.FINALIZE_RUN,
                            Math.addExact(stored.revision(), 1L),
                            null,
                            stored.firstEntryId(),
                            stored.finalEntryId(),
                            stored.profile(),
                            finalAccounting,
                            stored.outputContractId(),
                            stored.outputContractFingerprint(),
                            stored.parentSessionId(),
                            stored.parentRunId(),
                            stored.subrunDepth(),
                            JaException.cancelled(safeReason).code(),
                            safeReason,
                            null,
                            stored.createdAt(),
                            now,
                            now,
                            stored.cancellation());
                    CommitResult finishCommit = deps.runStore().commit(new RunCommit.FinishRun(
                            runKey,
                            stored.revision(),
                            tipEntryId,
                            effectiveFence,
                            EntryBatch.of(List.of()),
                            terminal,
                            terminal.errorCode(),
                            safeReason,
                            null,
                            List.of(RunTransitionRules.terminalMilestoneDraft(
                                    RunState.CANCELLED,
                                    JaErrorCode.CANCELLED.code(),
                                    safeReason,
                                    safeReason,
                                    "user:abort",
                                    cancelOpKey))));
                    run.onCommittedEvents(finishCommit.appendedEvents());
                    AgentResult<Object> result = new AgentResult<>(
                            runKey,
                            RunState.CANCELLED,
                            null,
                            null,
                            finalAccounting.consumedUsage(),
                            finalAccounting,
                            finalAccounting.turnCount(),
                            finalAccounting.activeDuration(),
                            JaException.cancelled(safeReason),
                            safeReason);
                    completeAllObservers(runKey, result, run, finishCommit.appendedEvents());
                    return;
                } catch (SessionConflictException conflict) {
                    Optional<StoredRun> latestOpt = deps.runStore().findRun(runKey);
                    if (latestOpt.isEmpty()) {
                        deps.admissionController().releaseRun(runKey);
                        return;
                    }
                    StoredRun latest = latestOpt.get();
                    if (latest.state().isTerminal()) {
                        completeFromStoredTerminal(run, latest, safeReason);
                        return;
                    }
                    if (convergedAfterAbortConflict(latest, effectiveFence)) {
                        LOGGER.debug(
                                "Abort converged cleanly after conflict for run {} in session {}",
                                run.runId(),
                                sessionId());
                        return;
                    }
                    if (attempt + 1 >= MAX_ABORT_CAS_ATTEMPTS) {
                        LOGGER.debug(
                                "Abort exhausted CAS retries for run {} in session {}: {}",
                                run.runId(),
                                sessionId(),
                                SensitiveDataSanitizer.sanitizeDiagnostic(
                                        extractMessage(conflict), MAX_DIAGNOSTIC_CHARS));
                    }
                }
            }
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.RUN_OUTCOME_UNKNOWN) {
                throw error;
            }
            LOGGER.warn(
                    "Failed to durably abort run {} in session {}: {}",
                    run.runId(),
                    sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to durably abort run {} in session {}: {}",
                    run.runId(),
                    sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
        }
    }

    /** Cancels an open (or ready when locally owned) suspension batch prior to abort convergence. */
    private void cancelSuspensionIfPresent(
            RunKey runKey, String safeReason, Instant now, boolean openOnly) {
        Optional<SuspensionBatch> openBatch = deps.suspensionStore().findOpen(runKey);
        if (openBatch.isEmpty()) {
            return;
        }
        SuspensionState state = openBatch.get().state();
        if (state == SuspensionState.OPEN || (!openOnly && state == SuspensionState.READY)) {
            deps.suspensionStore().cancelOpen(runKey, "user:abort", safeReason, now);
        }
    }

    /** Catalog and effective approval policy captured together for one durable abort attempt. */
    private record AbortToolContext(ToolCatalog toolCatalog, ApprovalPolicy approvalPolicy) {
    }

    /**
     * Resolves the pinned profile, active authorization, and merged catalog once per abort attempt.
     * Lookup failure returns {@code null} so callers fail closed and treat running intents as ambiguous.
     */
    private AbortToolContext resolveToolCatalogOrNull(RunCheckpoint checkpoint, StoredRun stored) {
        try {
            RunProfileSnapshot snapshot = checkpoint != null
                    ? checkpoint.profile()
                    : stored.profile();
            ResolvedRunProfile resolvedProfile = resolvedProfileFor(snapshot);
            RunEngine.TurnCatalogSnapshot catalogSnapshot =
                    deps.turnCatalogSnapshotSupplier().apply(resolvedProfile.definition());
            return catalogSnapshot == null
                    ? null
                    : new AbortToolContext(
                            catalogSnapshot.toolCatalog(),
                            resolvedProfile.effectiveApprovalPolicy());
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to resolve tool catalog during durable abort for run {}: {}",
                    stored.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
            return null;
        }
    }

    /**
     * Returns whether an intent must block direct cancellation using the shared
     * {@link ToolIntent#canSafeReplay} contract; missing catalogs, missing tools, or drifted
     * fingerprints fail closed as ambiguous.
     */
    private boolean isAmbiguousSideEffectIntent(
            ToolIntent intent, ToolCatalog toolCatalog, ApprovalPolicy approvalPolicy) {
        if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
            return true;
        }
        if (intent.state() != ToolIntentState.RUNNING) {
            return false;
        }
        if (intent.replayPolicy() != ReplayPolicy.SAFE) {
            return true;
        }
        AgentTool tool = toolCatalog == null
                ? null
                : toolCatalog.find(intent.toolName()).orElse(null);
        if (tool == null) {
            return true;
        }
        if (approvalPolicy == null) {
            return true;
        }
        String fingerprint = ToolBatchPreflight.computeToolFingerprint(tool, approvalPolicy);
        return !intent.canSafeReplay(tool.flags().replayPolicy(), fingerprint, true);
    }

    /** Returns the first tool intent that is {@code OUTCOME_UNKNOWN} or not replay-safe. */
    private ToolIntent findAmbiguousSideEffectIntent(
            RunKey runKey,
            RunCheckpoint checkpoint,
            ToolCatalog toolCatalog,
            ApprovalPolicy approvalPolicy) {
        if (checkpoint == null || checkpoint.batchId() == null) {
            return null;
        }
        for (ToolIntent intent : deps.runStore().findIntents(runKey, checkpoint.batchId())) {
            if (isAmbiguousSideEffectIntent(intent, toolCatalog, approvalPolicy)) {
                return intent;
            }
        }
        return null;
    }

    /**
     * Parks a run with ambiguous side effects in {@code OUTCOME_UNKNOWN} using a held fence,
     * transitioning any ambiguous {@code RUNNING} intents to {@code OUTCOME_UNKNOWN} first so
     * operator reconciliation can legally resolve them against the exact same catalog snapshot.
     */
    private void parkAsOutcomeUnknown(
            DefaultAgentRun<?> run,
            StoredRun stored,
            RunCheckpoint existingCp,
            String tipEntryId,
            ExecutionFence effectiveFence,
            ToolCatalog toolCatalog,
            ApprovalPolicy approvalPolicy) {
        StoredRun current = stored;
        String batchId = existingCp != null ? existingCp.batchId() : null;
        List<ToolIntent> unknownIntents = new ArrayList<>();
        List<PendingToolUnknownEvent> pendingToolEvents = new ArrayList<>();
        if (batchId != null) {
            String reason = "Non-replay-safe tool intent cannot be cancelled automatically";
            for (ToolIntent intent : deps.runStore().findIntents(current.key(), batchId)) {
                if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                    unknownIntents.add(intent);
                    continue;
                }
                if (intent.state() == ToolIntentState.RUNNING
                        && isAmbiguousSideEffectIntent(intent, toolCatalog, approvalPolicy)) {
                    CommitResult intentCommit = deps.runStore().commit(
                            new RunCommit.CommitToolIntentResult(
                                    current.key(),
                                    current.revision(),
                                    tipEntryId,
                                    effectiveFence,
                                    intent.batchId(),
                                    intent.callIndex(),
                                    ToolIntentState.OUTCOME_UNKNOWN,
                                    null,
                                    List.of(RunTransitionRules.toolOutcomeUnknownDraft(
                                            intent.batchId(),
                                            intent.callIndex(),
                                            intent.toolCallId(),
                                            intent.toolName(),
                                            intent.executionKey(),
                                            reason))));
                    current = intentCommit.run();
                    unknownIntents.add(intent);
                    Long toolCursor = findEventCursor(
                            intentCommit.appendedEvents(), "tool.outcome_unknown");
                    pendingToolEvents.add(new PendingToolUnknownEvent(
                            new AgentEvent.ToolOutcomeUnknown(
                                    current.key(),
                                    intent.batchId(),
                                    intent.callIndex(),
                                    intent.toolCallId(),
                                    intent.toolName(),
                                    intent.executionKey(),
                                    reason),
                            toolCursor));
                }
            }
        }
        ExecutionPhase targetPhase = existingCp != null ? existingCp.phase() : current.phase();
        if (!current.state().canTransitionTo(RunState.OUTCOME_UNKNOWN)
                && current.state().canTransitionTo(RunState.CANCEL_REQUESTED)) {
            RunCheckpoint cancelCp = buildTransitionCheckpoint(
                    current.key(), current, existingCp, tipEntryId, targetPhase);
            current = deps.runStore().commit(new RunCommit.AdvancePhase(
                    current.key(),
                    current.revision(),
                    tipEntryId,
                    effectiveFence,
                    targetPhase,
                    RunState.CANCEL_REQUESTED,
                    cancelCp,
                    List.of())).run();
        }
        RunCheckpoint unknownCp = buildTransitionCheckpoint(
                current.key(), current, existingCp, tipEntryId, targetPhase);
        CommitResult runUnknownCommit = deps.runStore().commit(new RunCommit.AdvancePhase(
                current.key(),
                current.revision(),
                tipEntryId,
                effectiveFence,
                targetPhase,
                RunState.OUTCOME_UNKNOWN,
                unknownCp,
                List.of(RunTransitionRules.runOutcomeUnknownDraft(batchId, unknownIntents))));
        transitionHandleToOutcomeUnknown(run);
        for (PendingToolUnknownEvent pending : pendingToolEvents) {
            publishRunEvent(current.key(), pending.event(), pending.cursor());
        }
        if (batchId != null && !batchId.isBlank()) {
            List<String> toolCallIds = unknownIntents.stream()
                    .map(ToolIntent::toolCallId)
                    .toList();
            Long runUnknownCursor = findEventCursor(
                    runUnknownCommit.appendedEvents(), RunTransitionRules.EVENT_RUN_OUTCOME_UNKNOWN);
            publishRunEvent(
                    current.key(),
                    new AgentEvent.RunOutcomeUnknown(current.key(), batchId, toolCallIds),
                    runUnknownCursor);
        }
    }

    /** Finds the committed journal cursor for the first event matching {@code eventType}. */
    private static Long findEventCursor(List<JournalEvent> appendedEvents, String eventType) {
        if (appendedEvents == null || appendedEvents.isEmpty()) {
            return null;
        }
        for (JournalEvent appended : appendedEvents) {
            if (eventType.equals(appended.eventType())) {
                return appended.cursor();
            }
        }
        return null;
    }

    /** Buffers a committed {@code ToolOutcomeUnknown} event until run parking succeeds. */
    private record PendingToolUnknownEvent(AgentEvent.ToolOutcomeUnknown event, Long cursor) {
    }

    /** Builds the next checkpoint snapshot aligned with {@code stored.revision() + 1}. */
    private static RunCheckpoint buildTransitionCheckpoint(
            RunKey runKey,
            StoredRun stored,
            RunCheckpoint existingCp,
            String tipEntryId,
            ExecutionPhase phase) {
        long nextRevision = Math.addExact(stored.revision(), 1L);
        if (existingCp != null) {
            return new RunCheckpoint(
                    existingCp.key(),
                    nextRevision,
                    phase,
                    existingCp.turnIndex(),
                    existingCp.expectedTipEntryId(),
                    existingCp.assistantEntryId(),
                    existingCp.batchId(),
                    existingCp.profile(),
                    existingCp.turn(),
                    existingCp.accounting(),
                    existingCp.output(),
                    existingCp.queues());
        }
        return new RunCheckpoint(
                runKey,
                nextRevision,
                phase,
                0,
                tipEntryId,
                null,
                null,
                stored.profile(),
                TurnSnapshot.initial(0),
                stored.accounting(),
                OutputProgress.none(),
                PendingQueues.empty());
    }

    /** Completes all local observer handles from an already-terminal durable record and releases admission state. */
    private void completeFromStoredTerminal(
            DefaultAgentRun<?> run, StoredRun stored, String fallbackReason) {
        AgentResult<?> existing = run != null ? run.terminalResult() : null;
        AgentResult<?> resolved;
        if (existing != null) {
            resolved = existing;
        } else {
            AgentResult<?> fromStore = deps.resultResolver().resolveWithRegisteredContract(stored);
            if (stored.state() != RunState.COMPLETED
                    && (stored.errorMessage() == null || stored.errorMessage().isBlank())
                    && fallbackReason != null
                    && !fallbackReason.isBlank()) {
                JaException baseFailure = fromStore.failure();
                JaException failure = baseFailure != null
                        ? JaException.of(
                                baseFailure.errorCode(),
                                baseFailure.retryable(),
                                baseFailure.httpStatus(),
                                baseFailure.retryAfter(),
                                fallbackReason,
                                null)
                        : (stored.state() == RunState.CANCELLED
                                ? JaException.cancelled(fallbackReason)
                                : JaException.internalError(fallbackReason, null));
                resolved = new AgentResult<>(
                        fromStore.runKey(),
                        fromStore.state(),
                        null,
                        null,
                        fromStore.usage(),
                        fromStore.accounting(),
                        fromStore.turnCount(),
                        fromStore.activeDuration(),
                        failure,
                        fallbackReason);
            } else {
                resolved = fromStore;
            }
        }
        if (existing == null && stored.state() == RunState.COMPLETED) {
            completeAllObserversFromStored(stored, resolved, run);
        } else {
            completeAllObservers(stored.key(), resolved, run);
        }
    }

    /** Transitions a local handle safely to {@code OUTCOME_UNKNOWN}, stepping via {@code CANCEL_REQUESTED} when required. */
    private static void transitionHandleToOutcomeUnknown(DefaultAgentRun<?> run) {
        RunState current = run.state();
        if (current.isTerminal() || current == RunState.OUTCOME_UNKNOWN) {
            return;
        }
        if (!current.canTransitionTo(RunState.OUTCOME_UNKNOWN)
                && current.canTransitionTo(RunState.CANCEL_REQUESTED)) {
            run.transitionState(RunState.CANCEL_REQUESTED);
        }
        run.transitionState(RunState.OUTCOME_UNKNOWN);
    }

    /** Normalizes blank cancellation reasons to a safe non-blank diagnostic string. */
    private static String normalizeAbortReason(String reason) {
        return reason == null || reason.isBlank() ? "Cancelled" : reason;
    }

    /** Returns whether a re-read after abort CAS conflict indicates another owner owns convergence. */
    private boolean convergedAfterAbortConflict(StoredRun latest, ExecutionFence attemptedFence) {
        if (latest.state().isTerminal() || latest.state() == RunState.CANCEL_REQUESTED) {
            return true;
        }
        ExecutionFence currentFence = latest.fence();
        if (currentFence == null) {
            return false;
        }
        return !deps.instanceId().equals(currentFence.ownerId())
                || currentFence.generation() > attemptedFence.generation();
    }

    /** Completes observers using the real durable compensation commit accounting and journal cursors. */
    private void completeFromCompensationCommit(
            DefaultAgentRun<?> run, CommitResult commit, Throwable error) {
        if (run.state().isTerminal()) {
            return;
        }
        StoredRun committed = commit.run();
        JaException failure = resolveCompensationFailure(committed, error);
        String safeReason = committed.errorMessage() != null
                ? SensitiveDataSanitizer.sanitizeDiagnostic(
                        committed.errorMessage(), MAX_DIAGNOSTIC_CHARS)
                : SensitiveDataSanitizer.sanitizeDiagnostic(
                        extractMessage(failure), MAX_DIAGNOSTIC_CHARS);
        RunAccounting accounting = committed.accounting() != null
                ? committed.accounting()
                : RunAccounting.ZERO;
        AgentResult<Object> result = new AgentResult<>(
                committed.key(),
                committed.state(),
                null,
                null,
                accounting.consumedUsage(),
                accounting,
                accounting.turnCount(),
                accounting.activeDuration(),
                failure,
                safeReason);
        completeAllObservers(committed.key(), result, run, commit.appendedEvents());
    }

    /** Preserves the durable error code committed by dispatch compensation instead of masking it as internal. */
    private static JaException resolveCompensationFailure(StoredRun committed, Throwable error) {
        if (error instanceof JaException jaError) {
            return jaError;
        }
        String message = committed.errorMessage() != null
                ? committed.errorMessage()
                : extractMessage(error);
        String code = committed.errorCode();
        if (code != null && !code.isBlank()) {
            for (JaErrorCode value : JaErrorCode.values()) {
                if (value.code().equals(code) || value.name().equals(code)) {
                    Integer status = value == JaErrorCode.EXECUTION_REJECTED ? 403 : null;
                    return JaException.of(value, false, status, null, message, error);
                }
            }
        }
        return JaException.internalError(message, error);
    }

    /** Completes all local observers as failed when durable failure is confirmed. */
    private void completeFailedUnexpectedly(DefaultAgentRun<?> run, Throwable error) {
        if (run.state().isTerminal()) {
            return;
        }
        JaException failure = error instanceof JaException jaError
                ? jaError
                : JaException.internalError(extractMessage(error), error);
        String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(
                extractMessage(failure), MAX_DIAGNOSTIC_CHARS);
        AgentResult<Object> result = new AgentResult<>(
                run.runKey(),
                RunState.FAILED,
                null,
                null,
                Usage.ZERO,
                RunAccounting.ZERO,
                0,
                Duration.ZERO,
                failure,
                safeReason);
        completeAllObservers(run.runKey(), result, run);
    }

    /** Registers a non-terminal handle under {@code stateLock}, deduplicated by object identity. */
    private void registerObserverLocked(DefaultAgentRun<?> run) {
        if (run == null || run.state().isTerminal() || closingOrClosed || lifecycle.isClosed()) {
            return;
        }
        List<DefaultAgentRun<?>> observers =
                observersByRunId.computeIfAbsent(run.runId(), ignored -> new ArrayList<>(2));
        if (!containsIdentity(observers, run)) {
            observers.add(run);
        }
    }

    /**
     * Drains all tracked handles for {@code runId} under {@code stateLock}, discarding that run's
     * command queues before removal whenever this session owned them.
     */
    private List<DefaultAgentRun<?>> drainObserversLocked(
            String runId, DefaultAgentRun<?> primary, boolean cacheTerminal) {
        boolean ownsCommandQueues = ownsCommandQueuesLocked(runId);
        if (ownsCommandQueues) {
            finishRunCommandQueuesLocked(runId);
        }
        List<DefaultAgentRun<?>> drained = new ArrayList<>(2);
        DefaultAgentRun<?> suspended = suspendedRunsById.remove(runId);
        DefaultAgentRun<?> reconcilable = reconcilableRunsById.remove(runId);
        if (!ownsCommandQueues && noTrackedLiveRunsLocked()) {
            transferDeferredCommandsLocked();
        }
        List<DefaultAgentRun<?>> registered = observersByRunId.remove(runId);
        pendingSignals.remove(runId);
        pendingAbortReasons.remove(runId);
        if (activeRun == null || !activeRun.runId().equals(runId)) {
            initFailureRetryCounts.remove(runId);
            carriedCompactionAccounting.remove(runId);
            latestPublishedSegmentByRunId.remove(runId);
        }
        if (primary != null) {
            drained.add(primary);
        }
        if (activeRun != null && activeRun.runId().equals(runId) && !containsIdentity(drained, activeRun)) {
            drained.add(activeRun);
        }
        if (suspended != null && !containsIdentity(drained, suspended)) {
            drained.add(suspended);
        }
        if (reconcilable != null && !containsIdentity(drained, reconcilable)) {
            drained.add(reconcilable);
        }
        if (registered != null) {
            for (DefaultAgentRun<?> observer : registered) {
                if (!containsIdentity(drained, observer)) {
                    drained.add(observer);
                }
            }
        }
        if (cacheTerminal && !drained.isEmpty()) {
            cacheTerminalLocked(drained.getFirst());
        }
        return drained;
    }

    /**
     * Defers local completion until its active segment releases permits and detaches the run.
     *
     * <p>Marked handles retain terminal publication ownership while reconciliation can otherwise
     * observe the committed terminal row before its cursor-bearing owner callback executes.
     */
    private boolean deferUntilSegmentExit(RunKey runKey, Runnable completion) {
        ExecutionSegment segment;
        List<DefaultAgentRun<?>> pendingHandles = new ArrayList<>();
        synchronized (stateLock) {
            segment = activeRun != null
                            && activeRun.runKey().equals(runKey)
                            && activeSegment != null
                    ? activeSegment
                    : null;
            if (segment != null) {
                if (activeRun != null && activeRun.runKey().equals(runKey)) {
                    pendingHandles.add(activeRun);
                }
                DefaultAgentRun<?> suspended = suspendedRunsById.get(runKey.runId());
                if (suspended != null && suspended.runKey().equals(runKey)
                        && !containsIdentity(pendingHandles, suspended)) {
                    pendingHandles.add(suspended);
                }
                DefaultAgentRun<?> reconcilable = reconcilableRunsById.get(runKey.runId());
                if (reconcilable != null && reconcilable.runKey().equals(runKey)
                        && !containsIdentity(pendingHandles, reconcilable)) {
                    pendingHandles.add(reconcilable);
                }
                for (DefaultAgentRun<?> observer : observersByRunId.getOrDefault(runKey.runId(), List.of())) {
                    if (observer.runKey().equals(runKey) && !containsIdentity(pendingHandles, observer)) {
                        pendingHandles.add(observer);
                    }
                }
                pendingHandles.forEach(DefaultAgentRun::markTerminalPublicationPending);
            }
        }
        if (segment == null) {
            return false;
        }
        segment.afterExit(() -> {
            try {
                completion.run();
            } finally {
                pendingHandles.forEach(DefaultAgentRun::clearTerminalPublicationPending);
            }
        });
        return true;
    }

    /** Completes all local observers for {@code runKey} with the exact same durable terminal result outside locks. */
    private void completeAllObservers(
            RunKey runKey, AgentResult<?> terminalResult, DefaultAgentRun<?> primary) {
        completeAllObservers(runKey, terminalResult, primary, List.of());
    }

    /** Completes all local observers after optionally recording committed terminal journal cursors. */
    private void completeAllObservers(
            RunKey runKey,
            AgentResult<?> terminalResult,
            DefaultAgentRun<?> primary,
            List<JournalEvent> appendedEvents) {
        if (deferUntilSegmentExit(
                runKey, () -> completeAllObservers(runKey, terminalResult, primary, appendedEvents))) {
            return;
        }
        List<DefaultAgentRun<?>> observers;
        synchronized (stateLock) {
            observers = drainObserversLocked(runKey.runId(), primary, true);
        }
        boolean publishedLive = false;
        for (DefaultAgentRun<?> observer : observers) {
            if (!publishedLive) {
                if (appendedEvents != null && !appendedEvents.isEmpty()) {
                    observer.onCommittedEvents(appendedEvents);
                }
                if (observer.completeInternal(terminalResult, true)) {
                    publishedLive = true;
                }
            } else {
                observer.completeSilently(terminalResult);
            }
        }
        deps.admissionController().releaseRun(runKey);
        deps.liveSequenceReleaser().accept(runKey);
    }

    /**
     * Resolves a terminal {@link AgentResult} for one specific observer handle so callers holding
     * an explicit unregistered {@link OutputContract} recover their typed DTO while corrupt or
     * mismatched structured payloads fail observation instead of returning {@code null}.
     */
    private AgentResult<?> resolveTerminalResultForObserver(
            StoredRun stored, AgentResult<?> fallbackResult, DefaultAgentRun<?> observer) {
        if (stored.state() == RunState.COMPLETED && observer.outputContract() != null) {
            return deps.resultResolver().resolveStrict(stored, observer.outputContract());
        }
        if (stored.state() == RunState.COMPLETED && stored.outputContractId() != null) {
            if (fallbackResult != null && fallbackResult.value() != null) {
                return fallbackResult;
            }
        }
        return fallbackResult;
    }

    /**
     * Completes all local observers from a durable {@code COMPLETED} snapshot, decoding per
     * observer contract so explicit unregistered contracts are honored without failing sibling
     * observers or leaking a {@code COMPLETED} result with a {@code null} structured value.
     */
    private void completeAllObserversFromStored(
            StoredRun stored, AgentResult<?> fallbackResult, DefaultAgentRun<?> primary) {
        RunKey runKey = stored.key();
        if (deferUntilSegmentExit(
                runKey, () -> completeAllObserversFromStored(stored, fallbackResult, primary))) {
            return;
        }
        List<DefaultAgentRun<?>> observers;
        synchronized (stateLock) {
            observers = drainObserversLocked(runKey.runId(), primary, false);
        }
        boolean publishedLive = false;
        DefaultAgentRun<?> cachedTerminal = null;
        for (DefaultAgentRun<?> observer : observers) {
            try {
                AgentResult<?> resolved =
                        resolveTerminalResultForObserver(stored, fallbackResult, observer);
                if (!publishedLive) {
                    if (observer.completeInternal(resolved, true)) {
                        publishedLive = true;
                    }
                } else {
                    observer.completeSilently(resolved);
                }
                if (cachedTerminal == null && observer.terminalResult() != null) {
                    cachedTerminal = observer;
                }
            } catch (RuntimeException decodeError) {
                observer.failObservation(decodeError);
            }
        }
        if (cachedTerminal != null) {
            synchronized (stateLock) {
                cacheTerminalLocked(cachedTerminal);
            }
        }
        deps.admissionController().releaseRun(runKey);
        deps.liveSequenceReleaser().accept(runKey);
    }

    /**
     * Completes all local observers for {@code runKey} without publishing to the live channel
     * because a peer runtime already committed and published the authoritative terminal event.
     */
    private void completeAllObserversSilently(
            RunKey runKey, StoredRun stored, AgentResult<?> fallbackResult) {
        if (deferUntilSegmentExit(
                runKey, () -> completeAllObserversSilently(runKey, stored, fallbackResult))) {
            return;
        }
        List<DefaultAgentRun<?>> observers;
        synchronized (stateLock) {
            observers = drainObserversLocked(runKey.runId(), null, false);
        }
        DefaultAgentRun<?> cachedTerminal = null;
        for (DefaultAgentRun<?> observer : observers) {
            try {
                AgentResult<?> resolved =
                        resolveTerminalResultForObserver(stored, fallbackResult, observer);
                observer.completeSilently(resolved);
                if (cachedTerminal == null && observer.terminalResult() != null) {
                    cachedTerminal = observer;
                }
            } catch (RuntimeException decodeError) {
                observer.failObservation(decodeError);
            }
        }
        if (cachedTerminal != null) {
            synchronized (stateLock) {
                cacheTerminalLocked(cachedTerminal);
            }
        }
        deps.admissionController().releaseRun(runKey);
        deps.liveSequenceReleaser().accept(runKey);
    }

    /** Ends local observation exceptionally on all registered handles without fabricating terminal state. */
    private void completeExceptionallyAllObservers(
            RunKey runKey, Throwable error, DefaultAgentRun<?> primary) {
        if (deferUntilSegmentExit(
                runKey, () -> completeExceptionallyAllObservers(runKey, error, primary))) {
            return;
        }
        List<DefaultAgentRun<?>> observers;
        synchronized (stateLock) {
            observers = drainObserversLocked(runKey.runId(), primary, false);
        }
        for (DefaultAgentRun<?> observer : observers) {
            observer.failObservation(error);
        }
        deps.admissionController().releaseRun(runKey);
    }

    /** Checks reference identity equality so distinct observer handles for one runId stay tracked. */
    private static boolean containsIdentity(List<DefaultAgentRun<?>> list, DefaultAgentRun<?> candidate) {
        for (DefaultAgentRun<?> item : list) {
            if (item == candidate) {
                return true;
            }
        }
        return false;
    }

    /** Resolves an idempotent replay against live handles or durable state with contract checks. */
    @SuppressWarnings("unchecked")
    private <T> AgentRun<T> resolveReplayRun(StoredRun stored, OutputContract<T> requestedContract) {
        if (requestedContract != null) {
            if (!Objects.equals(stored.outputContractId(), requestedContract.id())
                    || !Objects.equals(
                            stored.outputContractFingerprint(), requestedContract.fingerprint())) {
                throw JaException.suspensionConflict(
                        "OutputContract mismatch for replayed run '" + stored.runId() + "'");
            }
        }
        synchronized (stateLock) {
            DefaultAgentRun<?> live = liveOrSuspendedLocked(stored.runId());
            if (live != null) {
                return (AgentRun<T>) live;
            }
            DefaultAgentRun<?> cached = terminalCache.get(stored.runId());
            if (cached != null) {
                return (AgentRun<T>) cached;
            }
        }
        OutputContract<T> contract = requestedContract != null
                ? requestedContract
                : (OutputContract<T>) resolveRegisteredContract(stored);
        if (stored.state().isTerminal()) {
            return restoredTerminalRun(stored, contract);
        }
        // Register non-terminal replay handles with the reconciler so callers awaiting result()
        // converge automatically once the owning worker completes or cancels the durable run.
        DefaultAgentRun<T> snapshot;
        boolean settleForShutdown = false;
        synchronized (stateLock) {
            DefaultAgentRun<?> existing = liveOrSuspendedLocked(stored.runId());
            if (existing != null) {
                return (AgentRun<T>) existing;
            }
            snapshot = DefaultAgentRun.restoredSnapshot(
                    stored,
                    contract,
                    deps.liveEventChannel(),
                    deps.streamEpoch(),
                    deps.clock(),
                    this::abortHandle);
            snapshot.commandPort(runCommandPort);
            wireLiveSequence(snapshot);
            if (closingOrClosed || lifecycle.isClosed()) {
                settleForShutdown = true;
            } else {
                reconcilableRunsById.put(stored.runId(), snapshot);
                registerObserverLocked(snapshot);
            }
        }
        if (settleForShutdown) {
            snapshot.failObservation(shutdownObservationError());
        }
        return snapshot;
    }

    /** Returns a live active, suspended, or reconcilable run handle without inspecting terminal LRU. */
    private DefaultAgentRun<?> liveOrSuspendedLocked(String runId) {
        if (activeRun != null && activeRun.runId().equals(runId)) {
            return activeRun;
        }
        DefaultAgentRun<?> suspended = suspendedRunsById.get(runId);
        if (suspended != null) {
            return suspended;
        }
        return reconcilableRunsById.get(runId);
    }

    /**
     * Publishes a runtime-generated lifecycle event through the live or suspended run handle so
     * both middleware observers ({@code observeRun}) and {@link LiveEventChannel} receive it,
     * falling back directly to the live channel when no handle is resident in memory.
     */
    void publishRunEvent(RunKey runKey, AgentEvent event) {
        publishRunEvent(runKey, event, null);
    }

    /**
     * Publishes a runtime-generated lifecycle event with an optional committed
     * {@code journalCursor} so live listeners can deduplicate against journal replay in O(1).
     */
    void publishRunEvent(RunKey runKey, AgentEvent event, Long journalCursor) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(event, "event");
        DefaultAgentRun<?> target;
        synchronized (stateLock) {
            target = liveOrSuspendedLocked(runKey.runId());
        }
        if (target != null) {
            target.emitWithJournalCursor(event, journalCursor);
            return;
        }
        if (deps.liveEnvelopePublisher() == null && deps.liveEventChannel() == null) {
            return;
        }
        try {
            if (deps.liveEnvelopePublisher() != null) {
                deps.liveEnvelopePublisher().publish(runKey, journalCursor, event);
            } else {
                LiveRunEvent envelope = new LiveRunEvent(
                        runKey, deps.streamEpoch(), nextLiveSequence(runKey), journalCursor, event);
                deps.liveEventChannel().publish(runKey, envelope);
            }
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed fallback live event publish for run {}: {}",
                    runKey.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
        } finally {
            if (event instanceof AgentEvent.RunCompleted
                    || event instanceof AgentEvent.RunFailed
                    || (event instanceof AgentEvent.SubRunEnded
                            && isRunTerminalForSequenceCleanup(runKey))) {
                deps.liveSequenceReleaser().accept(runKey);
            }
        }
    }

    /** Returns whether {@code runKey} is already terminal or absent for fallback sequence cleanup. */
    private boolean isRunTerminalForSequenceCleanup(RunKey runKey) {
        synchronized (stateLock) {
            if (terminalCache.containsKey(runKey.runId())) {
                return true;
            }
        }
        try {
            return deps.runStore().findRun(runKey)
                    .map(run -> run.state().isTerminal())
                    .orElse(true);
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Returns the cooperative cancellation token of a live parent run, or {@link CancellationToken#none()}. */
    CancellationToken liveCancellation(String runId) {
        synchronized (stateLock) {
            DefaultAgentRun<?> live = liveOrSuspendedLocked(runId);
            return live == null ? CancellationToken.none() : live.cancellation();
        }
    }

    /** Rejects new runs, steering, follow-ups, or compaction while an open suspension owns the session. */
    private void ensureNoOpenSuspension() {
        synchronized (stateLock) {
            if (!suspendedRunsById.isEmpty()) {
                throw new SessionBusyException(sessionId());
            }
        }
    }

    /** Resolves the requested profile in this session scope, using only the configured default id. */
    private RunProfile resolveProfile(String profileId) {
        String effectiveId = profileId == null || profileId.isBlank()
                ? deps.defaultProfileId()
                : profileId;
        return deps.profileResolver().resolve(key, effectiveId)
                .orElseThrow(() -> JaException.invalidArgument(
                        "Unknown run profile: " + effectiveId));
    }

    /** Resolves the exact pinned definition and verifies its declared fingerprint version. */
    private RunProfile resolvePinnedProfile(RunProfileSnapshot snapshot) {
        RunProfile pinned = deps.profileResolver().resolveForRecovery(
                        key,
                        snapshot.profileId(),
                        snapshot.version(),
                        snapshot.fingerprint())
                .orElseThrow(() -> JaException.executionRejected(
                        "Pinned run profile '" + snapshot.profileId() + "' version '"
                                + snapshot.version() + "' is missing or revoked"));
        if (!RunFingerprints.matches(pinned, snapshot)) {
            throw JaException.executionRejected(
                    "Pinned run profile '" + snapshot.profileId()
                            + "' fingerprint does not match the frozen snapshot");
        }
        return pinned;
    }

    /** Resolves current active authorization without falling back to another profile. */
    private RunProfile resolveActiveProfile(String profileId) {
        return deps.profileResolver().resolve(key, profileId)
                .orElseThrow(() -> JaException.executionRejected(
                        "Active run profile '" + profileId + "' is missing or revoked"));
    }

    /** Builds the recovered policy view from the pinned definition and current active constraints. */
    private ResolvedRunProfile resolvedProfileFor(RunProfileSnapshot snapshot) {
        RunProfile pinned = resolvePinnedProfile(snapshot);
        RunProfile active = resolveActiveProfile(snapshot.profileId());
        return ResolvedRunProfile.from(
                pinned,
                snapshot,
                deps.approvalPolicy(),
                deps.contextPolicy(),
                deps.maxTurns(),
                deps.profileCeiling(),
                active);
    }

    /** Returns the active run's frozen policy view, or resolves the scoped default when idle. */
    private ResolvedRunProfile activeOrDefaultResolvedProfile() {
        DefaultAgentRun<?> run;
        synchronized (stateLock) {
            run = activeRun;
        }
        if (run != null) {
            return resolvedProfileForRun(run);
        }
        RunProfile profile = resolveProfile(null);
        RunProfileSnapshot snapshot = freezeEffectiveProfile(profile, RunOptions.empty(), null);
        return ResolvedRunProfile.from(
                profile,
                snapshot,
                deps.approvalPolicy(),
                deps.contextPolicy(),
                deps.maxTurns(),
                deps.profileCeiling(),
                profile);
    }

    /** Returns a live run's bound policy, restoring it from durable state only when necessary. */
    private ResolvedRunProfile resolvedProfileForRun(DefaultAgentRun<?> run) {
        ResolvedRunProfile resolved = run.resolvedProfile();
        if (resolved != null) {
            return resolved;
        }
        StoredRun stored = deps.runStore().findRun(run.runKey())
                .orElseThrow(() -> JaException.executionRejected(
                        "Active run '" + run.runId() + "' has no durable profile"));
        resolved = resolvedProfileFor(stored.profile());
        run.resolvedProfile(resolved);
        return resolved;
    }

    /** Returns the model used to validate attachments for the current session operation. */
    private ModelRef sessionOperationModel() {
        return activeOrDefaultResolvedProfile().snapshot().defaultModel();
    }

    /** Returns the target run's frozen model, falling back to the idle scoped default only if absent. */
    private ModelRef sessionOperationModel(String runId) {
        DefaultAgentRun<?> run;
        synchronized (stateLock) {
            run = liveOrSuspendedLocked(runId);
            if (run == null) {
                run = reconcilableRunsById.get(runId);
            }
        }
        return run == null ? sessionOperationModel() : resolvedProfileForRun(run).snapshot().defaultModel();
    }

    /** Resolves a stored structured-output contract only when registered with an exact fingerprint. */
    private OutputContract<?> resolveRegisteredContract(StoredRun stored) {
        if (stored.outputContractId() == null) {
            return null;
        }
        return deps.contractResolver().apply(stored.outputContractId())
                .filter(contract -> Objects.equals(
                        contract.fingerprint(), stored.outputContractFingerprint()))
                .orElse(null);
    }

    /**
     * Freezes caller narrowing against both the profile and runtime ceiling.
     *
     * <p>Explicit allowlists may not escalate beyond either layer. An empty non-null tool
     * allowlist retains the legacy no-op behavior; explicit {@link AccessScope#none()} never does.
     * Budget and turn caps are narrowed rather than replaced so a caller cannot remove a cap.
     */
    private RunProfileSnapshot freezeEffectiveProfile(
            RunProfile profile, RunOptions options, OutputContract<?> output) {
        RunOptions effectiveOptions = options == null ? RunOptions.empty() : options;
        ProfileCeiling ceiling = deps.profileCeiling();
        ModelRef defaultModel = profile.defaultModel();
        List<ModelRef> candidateModels = profile.candidateModels();
        for (ModelRef candidate : candidateModels) {
            if (!ceiling.permitsModel(candidate)) {
                throw JaException.executionRejected(
                        "Profile model '" + candidate.model() + "' is outside the runtime ceiling");
            }
        }
        if (effectiveOptions.model() != null) {
            if (!profile.isModelAllowed(effectiveOptions.model())) {
                throw JaException.executionRejected(
                        "Requested model is outside profile '" + profile.id() + "' candidateModels");
            }
            if (!ceiling.permitsModel(effectiveOptions.model())) {
                throw JaException.executionRejected(
                        "Requested model is outside the runtime profile ceiling");
            }
            defaultModel = effectiveOptions.model();
            candidateModels = List.of(defaultModel);
        }

        if (profile.toolScope().mode() == AccessScope.Mode.ONLY
                && !profile.toolScope().isSubsetOf(ceiling.toolScope())) {
            throw JaException.executionRejected(
                    "Profile tool scope exceeds the runtime ceiling");
        }
        AccessScope effectiveToolScope = profile.toolScope().intersect(ceiling.toolScope());
        if (effectiveOptions.toolAllowlist() != null
                && !effectiveOptions.toolAllowlist().isEmpty()) {
            for (String tool : effectiveOptions.toolAllowlist()) {
                if (!effectiveToolScope.permits(tool)) {
                    throw JaException.executionRejected(
                            "Requested tool '" + tool + "' is outside profile '"
                                    + profile.id() + "' effective tool scope");
                }
            }
            effectiveToolScope = effectiveToolScope.intersect(
                    AccessScope.only(effectiveOptions.toolAllowlist()));
        }
        if (profile.mcpServerScope().mode() == AccessScope.Mode.ONLY
                && !profile.mcpServerScope().isSubsetOf(ceiling.mcpServerScope())) {
            throw JaException.executionRejected(
                    "Profile MCP server scope exceeds the runtime ceiling");
        }
        AccessScope effectiveMcpScope =
                profile.mcpServerScope().intersect(ceiling.mcpServerScope());

        String outputContractId = output != null ? output.id() : null;
        RunBudget budget = RunBudget.narrow(
                ceiling.budget(),
                RunBudget.narrow(profile.defaultBudget(), effectiveOptions.budget()));
        PromptCachePolicy cachePolicy = effectiveOptions.cachePolicy() != null
                ? effectiveOptions.cachePolicy()
                : profile.cachePolicy();
        ThinkingLevel thinkingLevel = effectiveOptions.thinkingLevel() != null
                ? effectiveOptions.thinkingLevel()
                : profile.thinkingLevel();
        Integer effectiveMaxTokens = effectiveOptions.maxTokens() != null
                ? effectiveOptions.maxTokens()
                : deps.maxTokens();
        Double effectiveTemperature = effectiveOptions.temperature() != null
                ? effectiveOptions.temperature()
                : deps.temperature();
        ApprovalConstraints frozenApprovalConstraints = ApprovalConstraints.merge(
                ceiling.approvalConstraints(), profile.approvalConstraints());
        Integer frozenMaxTurns = minNullable(ceiling.maxTurns(), profile.maxTurns());
        String fingerprint = RunFingerprints.profile(profile);
        return new RunProfileSnapshot(
                profile.id(),
                profile.version(),
                fingerprint,
                key,
                defaultModel,
                candidateModels,
                scopeProjection(effectiveToolScope),
                scopeProjection(effectiveMcpScope),
                budget,
                profile.toolExecutionPolicy(),
                profile.loopGuardPolicy(),
                cachePolicy,
                thinkingLevel,
                profile.subRunPolicy(),
                outputContractId,
                effectiveMaxTokens,
                effectiveTemperature,
                effectiveToolScope,
                effectiveMcpScope,
                profile.contextPolicy(),
                frozenApprovalConstraints,
                frozenMaxTurns,
                "v3");
    }

    /** Projects an explicit scope into the legacy collection without changing its meaning. */
    private static Set<String> scopeProjection(AccessScope scope) {
        return scope.mode() == AccessScope.Mode.ONLY ? scope.allowedIds() : Set.of();
    }

    /** Returns the smallest non-null integer cap, or null when every layer is uncapped. */
    private static Integer minNullable(Integer first, Integer second) {
        if (first == null) {
            return second;
        }
        if (second == null) {
            return first;
        }
        return Math.min(first, second);
    }

    /**
     * Validates incoming attachments once against runtime policy and model capabilities, skipping
     * provider capability lookup entirely for plain-text messages.
     */
    private Map<AttachmentContent, ValidatedAttachment> validateAndDecodeAttachments(
            List<Message> messages, ModelRef model) {
        boolean hasAttachment = false;
        for (Message message : messages) {
            for (ContentBlock block : contentBlocks(message)) {
                if (block instanceof AttachmentContent) {
                    hasAttachment = true;
                    break;
                }
            }
            if (hasAttachment) {
                break;
            }
        }
        if (!hasAttachment) {
            return Map.of();
        }
        ModelCapabilities capabilities = deps.providerRegistry().resolve(model).capabilities(model);
        return deps.attachmentPolicy().validateAndDecode(messages, capabilities);
    }

    /** Encodes messages into entries while externalizing binary attachments into stored payloads. */
    private EntryBatch encodeMessages(
            List<Message> messages,
            String startParentId,
            long startVersion,
            Instant timestamp,
            Map<AttachmentContent, ValidatedAttachment> validatedBytes) {
        List<SessionEntry> entries = new ArrayList<>(messages.size());
        List<StoredAttachment> attachments = new ArrayList<>();
        AttachmentWriter writer = content -> {
            ValidatedAttachment validated = validatedBytes.get(content);
            byte[] bytes = validated != null ? validated.decodedBytes() : decodeBase64Once(content);
            String sha256 = validated != null
                    ? validated.sha256Hex()
                    : sha256Hex(bytes);
            String attachmentId = "att-" + UUID.randomUUID();
            String fileName = content instanceof DocumentContent document ? document.fileName() : null;
            AttachmentRef reference = new AttachmentRef(
                    attachmentId,
                    content.modality(),
                    content.mimeType(),
                    fileName,
                    bytes.length,
                    sha256);
            attachments.add(new StoredAttachment(reference, bytes));
            return reference;
        };
        String parentId = startParentId;
        long revision = startVersion;
        for (Message message : messages) {
            revision = Math.addExact(revision, 1L);
            SessionEntry entry = new SessionEntry(
                    UUID.randomUUID().toString(),
                    sessionId(),
                    parentId,
                    revision,
                    EntryType.MESSAGE,
                    MessageCodec.toJson(message, writer),
                    timestamp);
            entries.add(entry);
            parentId = entry.id();
        }
        return new EntryBatch(entries, attachments);
    }

    /** Extracts content blocks across sealed message variants. */
    private static List<ContentBlock> contentBlocks(Message message) {
        return switch (message) {
            case SystemMessage ignored -> List.of();
            case UserMessage user -> user.content();
            case AssistantMessage assistant -> assistant.content();
            case ToolResultMessage result -> result.content();
            default -> List.of();
        };
    }

    /** Obtains the fence required for an audited {@code OUTCOME_UNKNOWN} commit. */
    private ExecutionFence resolveFenceForResolution(
            StoredRun stored, ToolIntent target, Instant now) {
        if (stored.fence() != null && !stored.fence().isExpiredAt(now)) {
            return stored.fence();
        }
        long priorGeneration = stored.fence() == null
                ? target.generation()
                : Math.max(stored.fence().generation(), target.generation());
        long nextGeneration = Math.max(1L, Math.addExact(priorGeneration, 1L));
        return new ExecutionFence(deps.instanceId(), nextGeneration, now.plus(deps.leaseDuration()));
    }

    /**
     * Completes and evicts all observer handles for a parked {@code OUTCOME_UNKNOWN} run once an
     * operator resolves it to a terminal state, freeing the session slot immediately.
     */
    private void completeAndEvictParkedRun(
            StoredRun terminalRun, String reason, List<JournalEvent> appendedEvents) {
        String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(reason, MAX_DIAGNOSTIC_CHARS);
        JaException failure = terminalRun.state() == RunState.CANCELLED
                ? JaException.cancelled(safeReason)
                : JaException.runOutcomeUnknown(safeReason);
        AgentResult<Object> terminalResult = new AgentResult<>(
                terminalRun.key(),
                terminalRun.state(),
                null,
                null,
                terminalRun.accounting().consumedUsage(),
                terminalRun.accounting(),
                terminalRun.accounting().turnCount(),
                terminalRun.accounting().activeDuration(),
                failure,
                safeReason);
        completeAllObservers(terminalRun.key(), terminalResult, null, appendedEvents);
    }

    /**
     * Performs a strictly read-only lookup for an already-committed resolution operationKey when
     * the run or intent has already moved past {@code OUTCOME_UNKNOWN}. Propagates key-reuse conflicts.
     */
    private Optional<CommitResult> tryReplayResolution(
            StoredRun stored,
            RunCheckpoint existingCheckpoint,
            OutcomeResolutionRequest request) {
        String lookupKey = RunTransitionRules.RESOLUTION_OPERATION_PREFIX + request.operationKey();
        Optional<StoredOperation> existingOp = deps.runStore().findOperation(key, lookupKey);
        if (existingOp.isEmpty()) {
            return Optional.empty();
        }
        StoredOperation bound = existingOp.get();
        String fingerprint = RunTransitionRules.resolutionFingerprint(request);
        if (!bound.requestFingerprint().equals(fingerprint)) {
            throw new SessionConflictException(
                    key.sessionId(),
                    "Resolution operationKey '" + request.operationKey()
                            + "' was already used with a different disposition");
        }
        if (!stored.runId().equals(bound.runId())) {
            throw new SessionConflictException(
                    key.sessionId(),
                    "Resolution operationKey '" + request.operationKey()
                            + "' is bound to a different run");
        }
        StoredRun freshRun = stored;
        RunCheckpoint freshCheckpoint = null;
        SessionSnapshot sessionSnapshot = null;
        long watermark = 0L;
        boolean coherent = false;
        for (int attempt = 0; attempt < 3; attempt++) {
            freshRun = deps.runStore().findRun(stored.key()).orElse(stored);
            if (freshRun.state().isTerminal()) {
                freshCheckpoint = null;
                sessionSnapshot = snapshot();
                watermark = deps.eventJournal().highWatermark(freshRun.key());
                coherent = true;
                break;
            }
            freshCheckpoint = deps.runStore().findCheckpoint(stored.key()).orElse(null);
            sessionSnapshot = snapshot();
            watermark = deps.eventJournal().highWatermark(freshRun.key());
            StoredRun rechecked = deps.runStore().findRun(stored.key()).orElse(freshRun);
            if (rechecked.state().isTerminal()) {
                freshRun = rechecked;
                freshCheckpoint = null;
                sessionSnapshot = snapshot();
                watermark = deps.eventJournal().highWatermark(freshRun.key());
                coherent = true;
                break;
            }
            if (rechecked.revision() == freshRun.revision()
                    && freshCheckpoint != null
                    && freshCheckpoint.revision() == freshRun.revision()) {
                coherent = true;
                break;
            }
            freshRun = rechecked;
        }
        if (!coherent) {
            throw new SessionConflictException(
                    key.sessionId(),
                    "Unable to read a consistent resolution replay snapshot for run '"
                            + stored.runId()
                            + "' while run is actively advancing; retry");
        }
        if (freshRun.state().isTerminal()) {
            freshCheckpoint = null;
        } else if (freshCheckpoint != null && freshCheckpoint.revision() != freshRun.revision()) {
            freshCheckpoint = null;
        }
        if (sessionSnapshot == null) {
            sessionSnapshot = snapshot();
            watermark = deps.eventJournal().highWatermark(freshRun.key());
        }
        return Optional.of(new CommitResult(
                sessionSnapshot, freshRun, freshCheckpoint, watermark, true));
    }

    /** Reconciles a post-commit acknowledgement error against durable operation bindings read-only. */
    private Optional<CommitResult> tryReconcileAmbiguousResolutionCommit(
            RunKey runKey, OutcomeResolutionRequest request) {
        try {
            Optional<StoredRun> freshRun = deps.runStore().findRun(runKey);
            if (freshRun.isEmpty()) {
                return Optional.empty();
            }
            RunCheckpoint freshCheckpoint = deps.runStore().findCheckpoint(runKey).orElse(null);
            return tryReplayResolution(freshRun.get(), freshCheckpoint, request);
        } catch (SessionConflictException conflict) {
            throw conflict;
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    /**
     * Ensures an already-committed resolution replay still dispatches a runnable run (or settles a
     * locally parked terminal observer) without re-emitting resolution events.
     */
    private void reconcileReplayedResolutionDispatch(StoredRun replayedRun, String reason) {
        if (replayedRun == null) {
            return;
        }
        if (replayedRun.state() == RunState.RUNNING
                || replayedRun.state() == RunState.CANCEL_REQUESTED) {
            dispatchResolvedRun(replayedRun);
        } else if (replayedRun.state().isTerminal()
                && hasLocalNonTerminalObserver(replayedRun.runId())) {
            completeFromStoredTerminal(null, replayedRun, reason);
        }
    }

    /** Returns whether this session currently retains any local non-terminal observer for {@code runId}. */
    private boolean hasLocalNonTerminalObserver(String runId) {
        synchronized (stateLock) {
            if (activeRun != null
                    && activeRun.runId().equals(runId)
                    && !activeRun.state().isTerminal()) {
                return true;
            }
            if (suspendedRunsById.containsKey(runId) || reconcilableRunsById.containsKey(runId)) {
                return true;
            }
            List<DefaultAgentRun<?>> observers = observersByRunId.get(runId);
            return observers != null && !observers.isEmpty();
        }
    }

    /**
     * Builds the updated {@link ToolIntent} reflecting an operator disposition, projecting any
     * confirmed {@link ToolResult} safely through {@link ToolResultProjections} while retaining
     * the raw business receipt in {@link ToolIntent#result()}.
     */
    private ToolIntent buildResolvedIntent(
            ToolIntent current,
            OutcomeResolutionRequest request,
            ExecutionFence fence,
            Instant now) {
        ToolIntentState nextState;
        ToolResult rawResult;
        ToolResult projectedResult = null;
        switch (request.disposition()) {
            case CONFIRM_SUCCEEDED -> {
                nextState = ToolIntentState.SUCCEEDED;
                ToolResult confirmed = request.confirmedResult();
                if (confirmed != null) {
                    ToolResultProjections.ProjectedOutcome projected =
                            projectConfirmedResult(current, confirmed);
                    rawResult = projected.rawResult();
                    projectedResult = projected.projectedResult();
                } else {
                    rawResult = null;
                }
            }
            case CONFIRM_FAILED -> {
                nextState = ToolIntentState.FAILED;
                ToolResult confirmed = request.confirmedResult();
                if (confirmed != null) {
                    ToolResultProjections.ProjectedOutcome projected =
                            projectConfirmedResult(current, confirmed);
                    rawResult = projected.rawResult();
                    projectedResult = projected.projectedResult();
                } else {
                    rawResult = null;
                }
            }
            case AUTHORIZE_RETRY -> {
                nextState = ToolIntentState.PREPARED;
                rawResult = null;
            }
            case TERMINATE_RUN -> {
                nextState = ToolIntentState.FAILED;
                rawResult = new ToolResult(
                        List.of(TextContent.of(
                                SensitiveDataSanitizer.sanitizeDiagnostic(
                                        request.reason(), MAX_DIAGNOSTIC_CHARS))),
                        null,
                        true,
                        true,
                        Duration.ZERO);
            }
            default -> throw JaException.invalidArgument(
                    "Unsupported outcome disposition: " + request.disposition());
        }
        current.state().transitionTo(nextState);
        return new ToolIntent(
                current.run(),
                current.batchId(),
                current.callIndex(),
                current.toolCallId(),
                current.toolName(),
                current.arguments(),
                current.toolFingerprint(),
                current.replayPolicy(),
                current.executionKey(),
                nextState,
                current.attempt(),
                fence.generation(),
                rawResult,
                request.actor(),
                request.reason(),
                now,
                current.origin(),
                projectedResult);
    }

    /** Routes an operator-confirmed tool receipt through {@link ToolResultProjections#projectSafely}. */
    private ToolResultProjections.ProjectedOutcome projectConfirmedResult(
            ToolIntent current, ToolResult confirmedResult) {
        AgentTool tool = null;
        try {
            ToolCatalog catalog = deps.toolCatalogSupplier().get();
            if (catalog != null) {
                tool = catalog.find(current.toolName()).orElse(null);
            }
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Unable to resolve tool '{}' while projecting operator confirmation: {}",
                    current.toolName(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(
                            extractMessage(error), MAX_DIAGNOSTIC_CHARS));
        }
        ToolCallContext callContext = new ToolCallContext(
                key,
                current.run(),
                current.toolCallId(),
                current.executionKey(),
                current.attempt(),
                CancellationToken.none(),
                ToolUpdateSink.noop());
        return ToolResultProjections.projectSafely(
                deps.toolOutputProjector(),
                callContext,
                tool,
                current.toolName(),
                current.executionKey(),
                confirmedResult);
    }

    /** Locates the exact {@link ToolIntent} matching {@code callIndex} when present. */
    private static Optional<ToolIntent> findIntentOptional(List<ToolIntent> intents, int callIndex) {
        for (ToolIntent intent : intents) {
            if (intent.callIndex() == callIndex) {
                return Optional.of(intent);
            }
        }
        return Optional.empty();
    }

    /** Decodes one attachment payload strictly with standard Base64 semantics. */
    private static byte[] decodeBase64Once(AttachmentContent content) {
        try {
            return Base64.getDecoder().decode(content.base64Data());
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment("Attachment base64Data is not valid strict base64");
        }
    }

    /** Computes a lowercase hexadecimal SHA-256 digest. */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Extracts a non-blank safe message for diagnostics. */
    private static String extractMessage(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null
                && (current instanceof ExecutionException || current instanceof CancellationException)) {
            current = current.getCause();
        }
        return current.getMessage() == null || current.getMessage().isBlank()
                ? current.getClass().getSimpleName()
                : current.getMessage();
    }
}
