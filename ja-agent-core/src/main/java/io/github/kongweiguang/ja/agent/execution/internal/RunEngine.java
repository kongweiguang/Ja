/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.execution.internal;

import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.governance.BudgetTracker;
import io.github.kongweiguang.ja.agent.governance.ExecutionAdmissionController;
import io.github.kongweiguang.ja.agent.governance.LoopGuardEngine;
import io.github.kongweiguang.ja.agent.governance.PendingQueuePolicy;
import io.github.kongweiguang.ja.agent.internal.PendingMessageQueue;
import io.github.kongweiguang.ja.agent.output.StructuredOutputCoordinator;
import io.github.kongweiguang.ja.agent.output.StructuredOutputJson;
import io.github.kongweiguang.ja.agent.output.StructuredOutputValidator;
import io.github.kongweiguang.ja.agent.output.ToolFallbackStrategy;
import io.github.kongweiguang.ja.agent.output.ValidationOutcome;
import io.github.kongweiguang.ja.agent.profile.RequestPlanner;
import io.github.kongweiguang.ja.agent.profile.TurnPlanningInput;
import io.github.kongweiguang.ja.agent.suspension.AskUserTool;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
import io.github.kongweiguang.ja.agent.context.CompactionTrigger;
import io.github.kongweiguang.ja.agent.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.context.ContextUsage;
import io.github.kongweiguang.ja.agent.context.EffectiveModelOutput;
import io.github.kongweiguang.ja.agent.context.PromptSection;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.execution.ExecutionPhase;
import io.github.kongweiguang.ja.agent.execution.OutputProgress;
import io.github.kongweiguang.ja.agent.execution.PendingQueues;
import io.github.kongweiguang.ja.agent.execution.RunCheckpoint;
import io.github.kongweiguang.ja.agent.execution.TurnSnapshot;
import io.github.kongweiguang.ja.agent.governance.BudgetReservation;
import io.github.kongweiguang.ja.agent.governance.CostEstimator;
import io.github.kongweiguang.ja.agent.governance.LoopGuardDecision;
import io.github.kongweiguang.ja.agent.governance.MoneyAmount;
import io.github.kongweiguang.ja.agent.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntent;
import io.github.kongweiguang.ja.agent.execution.intent.ToolIntentState;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.middleware.ContextContribution;
import io.github.kongweiguang.ja.agent.middleware.ContextContributor;
import io.github.kongweiguang.ja.agent.middleware.TurnDecision;
import io.github.kongweiguang.ja.agent.output.OutputAttempt;
import io.github.kongweiguang.ja.agent.output.OutputCandidate;
import io.github.kongweiguang.ja.agent.output.OutputContract;
import io.github.kongweiguang.ja.agent.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.output.OutputViolation;
import io.github.kongweiguang.ja.agent.output.StructuredOutputStrategy;
import io.github.kongweiguang.ja.agent.profile.PlannedRequest;
import io.github.kongweiguang.ja.agent.profile.ProfileCeiling;
import io.github.kongweiguang.ja.agent.profile.RunFingerprints;
import io.github.kongweiguang.ja.agent.profile.RunProfile;
import io.github.kongweiguang.ja.agent.profile.RunProfileResolver;
import io.github.kongweiguang.ja.agent.profile.RunProfileSnapshot;
import io.github.kongweiguang.ja.agent.profile.ResolvedRunProfile;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.run.TurnContext;
import io.github.kongweiguang.ja.agent.store.command.CommitResult;
import io.github.kongweiguang.ja.agent.session.EntryBatch;
import io.github.kongweiguang.ja.agent.session.EntryType;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.store.transition.RunTransitionRules;
import io.github.kongweiguang.ja.agent.store.codec.MessageCodec;
import io.github.kongweiguang.ja.agent.run.QueueDrainMode;
import io.github.kongweiguang.ja.agent.store.command.RunCommit;
import io.github.kongweiguang.ja.agent.store.RunExecutionStore;
import io.github.kongweiguang.ja.agent.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.session.SessionEntry;
import io.github.kongweiguang.ja.agent.session.SessionReadView;
import io.github.kongweiguang.ja.agent.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.session.SessionStorageException;
import io.github.kongweiguang.ja.agent.store.SessionStore;
import io.github.kongweiguang.ja.agent.session.SessionTree;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.agent.store.SuspensionStore;
import io.github.kongweiguang.ja.agent.subrun.SubRunToolSupport;
import io.github.kongweiguang.ja.agent.suspension.ApprovalAnswer;
import io.github.kongweiguang.ja.agent.suspension.ApprovalPolicy;
import io.github.kongweiguang.ja.agent.suspension.ApprovalRequest;
import io.github.kongweiguang.ja.agent.suspension.ChildWaitResult;
import io.github.kongweiguang.ja.agent.suspension.InputSubmission;
import io.github.kongweiguang.ja.agent.suspension.ItemState;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionItem;
import io.github.kongweiguang.ja.agent.suspension.SuspensionState;
import io.github.kongweiguang.ja.agent.tool.AgentTool;
import io.github.kongweiguang.ja.agent.tool.ReplayPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolExecutionPolicy;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.CompletionRequest;
import io.github.kongweiguang.ja.ai.model.Message;
import io.github.kongweiguang.ja.ai.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.TextContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.ToolResultMessage;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.model.UserMessage;
import io.github.kongweiguang.ja.ai.spi.FallbackModelRouter;
import io.github.kongweiguang.ja.ai.spi.ModelProvider;
import io.github.kongweiguang.ja.ai.spi.ModelRouter;
import io.github.kongweiguang.ja.ai.spi.ProviderRegistry;
import io.github.kongweiguang.ja.ai.stream.AssistantMessageEvent;
import io.github.kongweiguang.ja.ai.stream.CancellationToken;
import io.github.kongweiguang.ja.ai.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import io.github.kongweiguang.ja.ai.stream.ModelEventSink;
import io.github.kongweiguang.ja.ai.http.ContextOverflowClassifier;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Single authoritative six-phase execution and recovery state machine for Ja 1.0 runs.
 *
 * <p>Fresh runs, approval/input/child-wait resumptions, crash recoveries, and idempotent retries
 * all advance through {@link #advance(ExecutionSegment)}. Every durable transition passes
 * through {@link RunExecutionStore#commit(RunCommit)} guarded by optimistic revision, expected tip,
 * and {@link SegmentLease} fencing so losing ownership immediately stops writes instead of
 * overwriting a newer owner.
 *
 * <p>All mutable per-segment state is confined to {@link SegmentState}; no {@code ThreadLocal}
 * state or framework-specific dependencies enter this class.
 *
 * @author kongweiguang
 */
public final class RunEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger(RunEngine.class);
    private static final int MAX_DIAGNOSTIC_CHARS = 1_024;
    private static final String MODEL_PURPOSE_TURN = "turn";
    /**
     * Shared daemon scheduler used solely for lightweight non-blocking deadline and TTFT
     * cancellation triggers so trickle-streaming SSE responses cannot bypass run time budgets.
     */
    private static final ScheduledExecutorService DEADLINE_SCHEDULER = createDeadlineScheduler();

    private final Dependencies deps;
    private final Duration ttftTimeout;
    private final OperationalMetrics operationalMetrics;
    private final List<AgentMiddleware> sortedMiddlewares;
    private final StructuredOutputValidator outputValidator;

    /**
     * Explicit reason explaining why an execution segment was requested to stop.
     *
     * <p>Distinguishes rolling {@link #RUNTIME_SHUTDOWN} from durable {@link #USER_CANCEL} so
     * graceful drain leaves safely recoverable checkpoints intact instead of finalizing runs as
     * business {@code CANCELLED}.
     *
     * @author kongweiguang
     */
    public enum StopCause {
        /** No stop has been requested. */
        NONE,
        /** Durable or cooperative cancellation initiated by a user or caller. */
        USER_CANCEL,
        /** Graceful runtime drain/shutdown that must preserve recoverable checkpoints. */
        RUNTIME_SHUTDOWN,
        /** Execution fence ownership was lost to expiry or another instance. */
        LEASE_LOST,
        /** Run wall-clock or active-duration budget deadline expired. */
        DEADLINE,
        /** Model call exceeded its configured time-to-first-token timeout. */
        TTFT_TIMEOUT
    }

    /** Creates the shared daemon timer scheduler with cancel-policy cleanup to prevent retention. */
    private static ScheduledExecutorService createDeadlineScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(
                1, Thread.ofPlatform().daemon(true).name("ja-run-deadline-", 0L).factory());
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    /**
     * Immutable runtime collaborator bundle wired into a {@link RunEngine}.
     *
     * @author kongweiguang
     * @param sessionStore session header, active-path read, and full-tree storage port
     * @param runExecutionStore durable run, lease, checkpoint, and tool-intent storage port
     * @param suspensionStore unified suspension-batch storage port
     * @param providerRegistry model provider registry
     * @param modelRouter candidate model router; defaults to {@link FallbackModelRouter#defaults()}
     * @param requestPlanner authoritative per-turn request planner
     * @param contextManager context usage accounting and anchor coordinator
     * @param compactionStrategy compaction strategy returning explicit four-state outcomes
     * @param contextPolicy context window, trigger, and overflow-recovery policy
     * @param toolBatchPreflight side-effect-free full-batch preflight evaluator
     * @param toolBatchExecutor unified tool-intent executor
     * @param structuredOutputCoordinator structured-output strategy selector and prompt formatter
     * @param middlewares ordered middleware chain invoked for {@code afterTurn} decisions
     * @param approvalPolicy approval policy governing tool fingerprints and timeouts
     * @param costEstimator optional monetary cost estimator; defaults to {@link CostEstimator#none()}
     * @param admissionController bounded tenant/global run concurrency controller
     * @param traceBridge framework-neutral trace propagation bridge; defaults to no-op
     * @param clock authoritative clock; defaults to UTC system clock
     * @param leaseDuration positive lease duration renewed continuously during active segments
     * @param maxTurns positive maximum turn ceiling per run
     * @param steeringMode drain mode for inner-loop steering messages
     * @param followUpMode drain mode for outer-loop follow-up messages
     */
    public record Dependencies(
            SessionStore sessionStore,
            RunExecutionStore runExecutionStore,
            SuspensionStore suspensionStore,
            ProviderRegistry providerRegistry,
            ModelRouter modelRouter,
            RequestPlanner requestPlanner,
            ContextManager contextManager,
            CompactionStrategy compactionStrategy,
            ContextPolicy contextPolicy,
            ToolBatchPreflight toolBatchPreflight,
            ToolBatchExecutor toolBatchExecutor,
            StructuredOutputCoordinator structuredOutputCoordinator,
            List<AgentMiddleware> middlewares,
            ApprovalPolicy approvalPolicy,
            CostEstimator costEstimator,
            ExecutionAdmissionController admissionController,
            ExecutionTraceBridge traceBridge,
            Clock clock,
            Duration leaseDuration,
            int maxTurns,
            QueueDrainMode steeringMode,
            QueueDrainMode followUpMode,
            PendingQueuePolicy pendingQueuePolicy,
            RunProfileResolver profileResolver,
            ProfileCeiling profileCeiling,
            Supplier<ToolCatalog> toolCatalogSupplier) {
        /** Backward-compatible constructor defaulting queue bounds to {@link PendingQueuePolicy#defaults()}. */
        public Dependencies(
                SessionStore sessionStore,
                RunExecutionStore runExecutionStore,
                SuspensionStore suspensionStore,
                ProviderRegistry providerRegistry,
                ModelRouter modelRouter,
                RequestPlanner requestPlanner,
                ContextManager contextManager,
                CompactionStrategy compactionStrategy,
                ContextPolicy contextPolicy,
                ToolBatchPreflight toolBatchPreflight,
                ToolBatchExecutor toolBatchExecutor,
                StructuredOutputCoordinator structuredOutputCoordinator,
                List<AgentMiddleware> middlewares,
                ApprovalPolicy approvalPolicy,
                CostEstimator costEstimator,
                ExecutionAdmissionController admissionController,
                ExecutionTraceBridge traceBridge,
                Clock clock,
                Duration leaseDuration,
                int maxTurns,
                QueueDrainMode steeringMode,
                QueueDrainMode followUpMode) {
            this(
                    sessionStore,
                    runExecutionStore,
                    suspensionStore,
                    providerRegistry,
                    modelRouter,
                    requestPlanner,
                    contextManager,
                    compactionStrategy,
                    contextPolicy,
                    toolBatchPreflight,
                    toolBatchExecutor,
                    structuredOutputCoordinator,
                    middlewares,
                    approvalPolicy,
                    costEstimator,
                    admissionController,
                    traceBridge,
                    clock,
                    leaseDuration,
                    maxTurns,
                    steeringMode,
                    followUpMode,
                    PendingQueuePolicy.defaults());
        }

        /** Retains the original dependency signature with no live profile resolver. */
        public Dependencies(
                SessionStore sessionStore,
                RunExecutionStore runExecutionStore,
                SuspensionStore suspensionStore,
                ProviderRegistry providerRegistry,
                ModelRouter modelRouter,
                RequestPlanner requestPlanner,
                ContextManager contextManager,
                CompactionStrategy compactionStrategy,
                ContextPolicy contextPolicy,
                ToolBatchPreflight toolBatchPreflight,
                ToolBatchExecutor toolBatchExecutor,
                StructuredOutputCoordinator structuredOutputCoordinator,
                List<AgentMiddleware> middlewares,
                ApprovalPolicy approvalPolicy,
                CostEstimator costEstimator,
                ExecutionAdmissionController admissionController,
                ExecutionTraceBridge traceBridge,
                Clock clock,
                Duration leaseDuration,
                int maxTurns,
                QueueDrainMode steeringMode,
                QueueDrainMode followUpMode,
                PendingQueuePolicy pendingQueuePolicy) {
            this(
                    sessionStore,
                    runExecutionStore,
                    suspensionStore,
                    providerRegistry,
                    modelRouter,
                    requestPlanner,
                    contextManager,
                    compactionStrategy,
                    contextPolicy,
                    toolBatchPreflight,
                    toolBatchExecutor,
                    structuredOutputCoordinator,
                    middlewares,
                    approvalPolicy,
                    costEstimator,
                    admissionController,
                    traceBridge,
                    clock,
                    leaseDuration,
                    maxTurns,
                    steeringMode,
                    followUpMode,
                    pendingQueuePolicy,
                    null,
                    ProfileCeiling.unrestricted(),
                    null);
        }

        /** Validates required collaborators, fills safe defaults, and freezes middleware order. */
        public Dependencies {
            Objects.requireNonNull(sessionStore, "sessionStore");
            Objects.requireNonNull(runExecutionStore, "runExecutionStore");
            Objects.requireNonNull(suspensionStore, "suspensionStore");
            Objects.requireNonNull(providerRegistry, "providerRegistry");
            modelRouter = modelRouter == null ? FallbackModelRouter.defaults() : modelRouter;
            Objects.requireNonNull(requestPlanner, "requestPlanner");
            Objects.requireNonNull(contextManager, "contextManager");
            Objects.requireNonNull(compactionStrategy, "compactionStrategy");
            Objects.requireNonNull(contextPolicy, "contextPolicy");
            Objects.requireNonNull(toolBatchPreflight, "toolBatchPreflight");
            Objects.requireNonNull(toolBatchExecutor, "toolBatchExecutor");
            Objects.requireNonNull(structuredOutputCoordinator, "structuredOutputCoordinator");
            middlewares = middlewares == null ? List.of() : List.copyOf(middlewares);
            Objects.requireNonNull(approvalPolicy, "approvalPolicy");
            costEstimator = costEstimator == null ? CostEstimator.none() : costEstimator;
            Objects.requireNonNull(admissionController, "admissionController");
            traceBridge = traceBridge == null ? ExecutionTraceBridge.noop() : traceBridge;
            clock = clock == null ? Clock.systemUTC() : clock;
            Objects.requireNonNull(leaseDuration, "leaseDuration");
            if (leaseDuration.isZero() || leaseDuration.isNegative()) {
                throw JaException.invalidArgument("leaseDuration must be positive");
            }
            if (maxTurns <= 0) {
                throw JaException.invalidArgument("maxTurns must be positive");
            }
            Objects.requireNonNull(steeringMode, "steeringMode");
            Objects.requireNonNull(followUpMode, "followUpMode");
            pendingQueuePolicy = pendingQueuePolicy == null
                    ? PendingQueuePolicy.defaults()
                    : pendingQueuePolicy;
            profileCeiling = profileCeiling == null
                    ? ProfileCeiling.unrestricted()
                    : profileCeiling;
        }
    }

    /**
     * Atomic per-turn extension view so tools, prompt sections, and context contributors all
     * observe the exact same snapshot even if an extension refreshes mid-turn.
     *
     * @author kongweiguang
     * @param toolCatalog merged tool catalog snapshot for this turn
     * @param promptSections merged prompt sections derived from the same extension view
     * @param contextContributors optional merged context contributors; null uses planner default
     */
    public record TurnCatalogSnapshot(
            ToolCatalog toolCatalog,
            List<PromptSection> promptSections,
            List<ContextContributor> contextContributors) {
        /** Validates required catalog and freezes section and contributor collections. */
        public TurnCatalogSnapshot {
            Objects.requireNonNull(toolCatalog, "toolCatalog");
            promptSections = promptSections == null ? List.of() : List.copyOf(promptSections);
            contextContributors = contextContributors == null ? null : List.copyOf(contextContributors);
        }
    }

    /**
     * Minimal handle contract bridging {@link RunEngine} to a live run facade without exposing
     * {@code AgentSession} or {@code DefaultAgentRun} internals.
     *
     * @author kongweiguang
     */
    public interface RunHandle {
        /** Returns the tenant-scoped identity of the active run. */
        RunKey runKey();

        /** Returns the cooperative cancellation token bound to this run. */
        CancellationToken cancellation();

        /** Updates the handle's observed lifecycle state after a durable transition. */
        void transitionState(RunState target);

        /** Publishes one milestone or transient live event to attached observers. */
        void emit(AgentEvent event);

        /**
         * Publishes one milestone or transient live event together with its exact committed journal
         * cursor when persisted atomically ahead of live delivery.
         *
         * @param event live domain event to publish
         * @param journalCursor committed journal cursor matching {@code event}, or {@code null}
         */
        default void emit(AgentEvent event, Long journalCursor) {
            emit(event);
        }

        /** Delivers the finalized terminal result once the run finishes. */
        void complete(AgentResult<?> result);

        /** Marks a deferred segment-owned terminal publication for reconciliation guards. */
        default void markTerminalPublicationPending() {
            // Direct test handles have no session reconciliation race.
        }

        /** Clears the deferred terminal publication marker after owner completion. */
        default void clearTerminalPublicationPending() {
            // Direct test handles have no session reconciliation race.
        }

        /** Returns whether deferred owner completion still has terminal publication ownership. */
        default boolean isTerminalPublicationPending() {
            return false;
        }

        /** Drains inner-loop steering messages according to {@code mode}. */
        List<UserMessage> drainSteering(QueueDrainMode mode);

        /** Drains outer-loop follow-up messages according to {@code mode}. */
        List<UserMessage> drainFollowUp(QueueDrainMode mode);

        /**
         * Selects the next pending command set and may close its run-scoped acceptance boundary.
         *
         * <p>Production handles override this to perform selection and boundary closure under the
         * session queue lock; the default keeps direct engine test handles functional.
         *
         * @param steeringMode inner-loop drain policy
         * @param followUpMode outer-loop drain policy
         * @param allowFollowUp whether a follow-up may be selected after steering
         * @param closeBoundaryIfEmpty whether an empty selection closes command acceptance
         * @return selected messages in their queue category
         */
        default PendingQueues drainPendingCommands(
                QueueDrainMode steeringMode,
                QueueDrainMode followUpMode,
                boolean allowFollowUp,
                boolean closeBoundaryIfEmpty) {
            List<UserMessage> steering = drainSteering(steeringMode);
            if (!steering.isEmpty() || !allowFollowUp) {
                return new PendingQueues(steering, List.of());
            }
            return new PendingQueues(List.of(), drainFollowUp(followUpMode));
        }

        /**
         * Peeks pending live commands without removing them from bounded session queues so
         * capacity remains reserved until durable turn persistence succeeds.
         */
        default PendingQueues peekPendingCommands(
                QueueDrainMode steeringMode,
                QueueDrainMode followUpMode,
                boolean allowFollowUp,
                boolean closeBoundaryIfEmpty) {
            return drainPendingCommands(steeringMode, followUpMode, allowFollowUp, closeBoundaryIfEmpty);
        }

        /** Consumes previously peeked head messages after durable turn persistence succeeds. */
        default void confirmPendingCommandsConsumed(int steeringCount, int followUpCount) {}

        /** Reopens a closed acceptance boundary when finalization fails without committing. */
        default void reopenPendingCommandBoundary() {}

        /** Records an unresolved ambiguous turn commit for revision-based reconciliation on next load. */
        default void deferPendingCommandAck(
                long preCommitRevision,
                int steeringCount,
                int followUpCount,
                boolean closedBoundary) {}

        /** Reconciles any deferred ambiguous command acknowledgement against durable run revision. */
        default void reconcilePendingCommandAck(long durableRevision, boolean terminal) {}

        /** Returns the active structured-output contract, or {@code null} when unconstrained. */
        OutputContract<?> outputContract();

        /**
         * Returns the pinned definition and effective per-run policies when supplied by a session.
         * Direct legacy engine handles may return {@code null} and use dependency defaults.
         */
        default ResolvedRunProfile resolvedProfile() {
            return null;
        }

        /** Returns the current immutable tool catalog snapshot visible to this run. */
        ToolCatalog currentToolCatalog();

        /** Returns the stable leading system prompt text; defaults to empty string. */
        default String systemPrompt() {
            return "";
        }

        /** Returns ordered stable prompt sections placed in the cached system prefix. */
        default List<PromptSection> promptSections() {
            return List.of();
        }

        /** Returns an optional explicit output token cap for model requests. */
        default Integer maxTokens() {
            return null;
        }

        /** Returns an optional sampling temperature for model requests. */
        default Double temperature() {
            return null;
        }

        /** Captures one atomic extension view for the current turn. */
        default TurnCatalogSnapshot captureTurnCatalog() {
            return new TurnCatalogSnapshot(currentToolCatalog(), promptSections(), null);
        }

        /** Returns the per-session context manager isolating anchor and calibration state. */
        default ContextManager contextManager() {
            return null;
        }

        /**
         * Returns the active stop cause for this run handle so rolling runtime shutdown can exit
         * cleanly without finalizing the durable run as business {@code CANCELLED}.
         */
        default StopCause stopCause() {
            return StopCause.NONE;
        }

        /**
         * Optional hook invoked after a durable store commit appends new journal events so live
         * delivery channels can publish exact {@code journalCursor} values without re-querying.
         */
        default void onCommittedEvents(List<JournalEvent> appendedEvents) {
            // Live delivery hooks may override when attached to a journal-backed channel.
        }
    }

    /**
     * Creates a run engine wired to the supplied immutable dependency bundle without a separate
     * time-to-first-token timeout.
     *
     * @param dependencies required stores, planners, governance controllers, and policies
     */
    public RunEngine(Dependencies dependencies) {
        this(dependencies, null);
    }

    /**
     * Creates a run engine with an optional time-to-first-token (TTFT) ceiling enforced on actual
     * streamed model content/thinking/tool-call output (never reset by headers or keepalives).
     *
     * @param dependencies required stores, planners, governance controllers, and policies
     * @param ttftTimeout optional positive TTFT limit, or {@code null} to disable
     */
    public RunEngine(Dependencies dependencies, Duration ttftTimeout) {
        this(dependencies, ttftTimeout, OperationalMetrics.noop());
    }

    /**
     * Creates a run engine with optional TTFT timeout and operational metrics instrumentation.
     *
     * @param dependencies required stores, planners, governance controllers, and policies
     * @param ttftTimeout optional positive TTFT limit, or {@code null} to disable
     * @param operationalMetrics optional metrics sink forwarded to segment leases; null uses no-op
     */
    public RunEngine(
            Dependencies dependencies, Duration ttftTimeout, OperationalMetrics operationalMetrics) {
        this.deps = Objects.requireNonNull(dependencies, "dependencies");
        if (ttftTimeout != null && (ttftTimeout.isZero() || ttftTimeout.isNegative())) {
            throw JaException.invalidArgument("ttftTimeout must be positive");
        }
        this.ttftTimeout = ttftTimeout;
        this.operationalMetrics = operationalMetrics == null
                ? OperationalMetrics.noop()
                : operationalMetrics;
        List<AgentMiddleware> ordered = new ArrayList<>(deps.middlewares());
        ordered.sort(Comparator.comparingInt(AgentMiddleware::order));
        this.sortedMiddlewares = List.copyOf(ordered);
        this.outputValidator = new StructuredOutputValidator();
    }

    /**
     * Advances a dispatched {@link ExecutionSegment} across the six orthogonal
     * {@link ExecutionPhase}s until it reaches a terminal or durable blocked state.
     *
     * <p>Takes ownership of {@code executionSegment} (including its pre-acquired admission permits)
     * and activates {@link ExecutionSegment#traceContext()} immediately on entry so logs, store
     * calls, and outbound model/tool spans inherit the caller's trace context.
     *
     * @param executionSegment admitted segment bundle owned and closed by this call
     */
    public void advance(ExecutionSegment executionSegment) {
        Objects.requireNonNull(executionSegment, "executionSegment");
        RunHandle handle = Objects.requireNonNull(executionSegment.handle(), "executionSegment.handle()");
        ExecutionFence initialFence =
                Objects.requireNonNull(executionSegment.fence(), "executionSegment.fence()");
        TraceContext callerTrace = executionSegment.traceContext() != null
                ? executionSegment.traceContext()
                : deps.traceBridge().capture();
        try {
            advanceSegment(handle, initialFence, callerTrace, executionSegment);
        } finally {
            if (!executionSegment.isDispatcherManaged()) {
                executionSegment.completeAfterExit();
            }
        }
    }

    /**
     * Legacy entry point retained for direct unit-test callers that have not migrated to
     * {@link #advance(ExecutionSegment)}. Acquires run admission permits locally.
     *
     * @param handle run handle mediating events, queues, cancellation, and completion
     * @param initialFence execution fence obtained from claiming the run
     * @deprecated Prefer {@link #advance(ExecutionSegment)}.
     */
    @Deprecated(forRemoval = false)
    public void advance(RunHandle handle, ExecutionFence initialFence) {
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(initialFence, "initialFence");
        RunKey runKey = Objects.requireNonNull(handle.runKey(), "handle.runKey()");
        TraceContext callerTrace = deps.traceBridge().capture();
        try (CancellationTokenSource admitCancel = new CancellationTokenSource();
                AutoCloseable parentReg = linkCancellation(handle.cancellation(), admitCancel);
                ExecutionAdmissionController.AdmissionPermit runPermit =
                        deps.admissionController().acquireRun(runKey.sessionKey().tenantId(), admitCancel)) {
            advanceSegment(handle, initialFence, callerTrace, runPermit);
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.CANCELLED) {
                LOGGER.debug("Run segment {} interrupted before start: {}", runKey.runId(), error.getMessage());
                return;
            }
            throw error;
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw JaException.internalError(
                    "Failed while managing run segment lifecycle for " + runKey.runId(), error);
        }
    }

    /** Executes one fenced segment while guaranteeing trace activation and resource release. */
    private void advanceSegment(
            RunHandle handle,
            ExecutionFence initialFence,
            TraceContext callerTrace,
            AutoCloseable ownedResource) {
        RunKey runKey = Objects.requireNonNull(handle.runKey(), "handle.runKey()");
        long segmentStartNanos = System.nanoTime();
        AutoCloseable ownedToClose =
                (ownedResource instanceof ExecutionSegment execSegment && execSegment.isDispatcherManaged())
                        ? null
                        : ownedResource;
        try (AutoCloseable owned = ownedToClose;
                TraceScope ignored = deps.traceBridge().activate(callerTrace);
                CancellationTokenSource segmentCancel = new CancellationTokenSource();
                AutoCloseable parentReg = linkCancellation(handle.cancellation(), segmentCancel);
                SegmentLease lease = SegmentLease.create(
                        deps.runExecutionStore(),
                        runKey,
                        initialFence,
                        deps.leaseDuration(),
                        deps.clock(),
                        () -> segmentCancel.cancel("Execution fence lost"),
                        intent -> segmentCancel.cancel(
                                defaultReason(intent == null ? null : intent.reason(), "Cancellation requested")),
                        operationalMetrics)) {
            if (!lease.startEnsuringFreshLease()) {
                if (isRecoverableAfterLeaseActivationFailure(runKey, initialFence)) {
                    throw new SessionStorageException(
                            "Recoverable lease activation failure before execution start for run "
                                    + runKey.runId(),
                            null);
                }
                LOGGER.warn(
                        "Stopping run segment {} because execution fence {} is no longer eligible before start",
                        runKey.runId(),
                        initialFence);
                return;
            }
            SegmentState segment = loadSegmentState(
                    handle,
                    runKey,
                    lease,
                    segmentCancel,
                    segmentStartNanos,
                    ownedResource instanceof ExecutionSegment execSegment ? execSegment : null);
            if (segment == null) {
                return;
            }
            try {
                driveLoop(segment);
            } finally {
                captureUnpersistedAccounting(segment);
            }
            if (ownedResource instanceof ExecutionSegment execSegment) {
                if (segment.run.state() == RunState.SUSPENDED
                        || segment.run.state() == RunState.OUTCOME_UNKNOWN) {
                    execSegment.releaseSessionPermit();
                } else if (!segment.run.state().isTerminal()
                        && (lease.isFenceLost()
                                || lease.currentFence().isExpiredAt(deps.clock().instant()))) {
                    execSegment.requestLeaseReacquireAfterExit();
                }
            }
        } catch (TransientProfileResolutionException transientFailure) {
            if (ownedResource instanceof ExecutionSegment execSegment) {
                execSegment.requestLeaseReacquireAfterExit();
            }
            LOGGER.info(
                    "Pausing run {} after transient profile resolver failure: {}",
                    runKey.runId(),
                    safeError(transientFailure.error().getMessage()));
            return;
        } catch (SessionConflictException conflict) {
            if (ownedResource instanceof ExecutionSegment execSegment) {
                execSegment.requestLeaseReacquireAfterExit();
            }
            LOGGER.warn(
                    "Stopping run segment {} due to store conflict/fence loss: {}",
                    runKey.runId(),
                    safeError(conflict.getMessage()));
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.CANCELLED) {
                LOGGER.debug("Run segment {} interrupted before start: {}", runKey.runId(), error.getMessage());
                return;
            }
            throw error;
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw JaException.internalError(
                    "Failed while managing run segment lifecycle for " + runKey.runId(), error);
        }
    }

    /**
     * Checks whether a run remains eligible for local bounded reacquisition after lease activation
     * failed, because stores return {@code FENCE_LOST} for both ordinary expiry and peer takeover.
     */
    private boolean isRecoverableAfterLeaseActivationFailure(
            RunKey runKey, ExecutionFence initialFence) {
        try {
            Optional<StoredRun> freshOpt = deps.runExecutionStore().findRun(runKey);
            if (freshOpt.isEmpty()) {
                return false;
            }
            StoredRun fresh = freshOpt.get();
            if (fresh.state() != RunState.ACCEPTED
                    && fresh.state() != RunState.RUNNING
                    && fresh.state() != RunState.CANCEL_REQUESTED) {
                return false;
            }
            return fresh.fence() == null
                    || fresh.fence().isExpiredAt(deps.clock().instant())
                    || Objects.equals(fresh.fence().ownerId(), initialFence.ownerId());
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    /** Marks the segment for post-exit lease reconciliation/reacquisition and stops loop execution. */
    private void markLeaseExpiredAndAbort(SegmentState segment, String reason) {
        segment.finished = true;
        if (segment.executionSegment != null) {
            segment.executionSegment.requestLeaseReacquireAfterExit();
        }
        segment.cancelToken.cancel(reason);
    }

    /** Merges non-persisted settled compaction accounting monotonically into checkpoint accounting. */
    private static RunAccounting mergeCarriedAccounting(
            RunAccounting checkpointAccounting, RunAccounting carried) {
        return ExecutionSegment.mergeCarriedAccounting(checkpointAccounting, carried);
    }

    /** Captures any settled usage ahead of the latest durable checkpoint before a segment exits. */
    private static void captureUnpersistedAccounting(SegmentState segment) {
        if (segment == null || segment.executionSegment == null || segment.run.state().isTerminal()) {
            return;
        }
        RunAccounting current = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        RunAccounting persisted = segment.checkpoint.accounting();
        if (isAccountingAhead(current, persisted)) {
            segment.executionSegment.recordSettledAccounting(current);
        } else {
            segment.executionSegment.markCarriedAccountingPersisted();
        }
    }

    /** Returns whether {@code current} contains settled charges not yet present in {@code persisted}. */
    private static boolean isAccountingAhead(RunAccounting current, RunAccounting persisted) {
        if (current.modelCalls() > persisted.modelCalls()
                || current.toolCalls() > persisted.toolCalls()
                || (current.unknownUsagePresent() && !persisted.unknownUsagePresent())
                || current.activeDuration().compareTo(persisted.activeDuration()) > 0) {
            return true;
        }
        Usage cu = current.consumedUsage();
        Usage pu = persisted.consumedUsage();
        if (cu.totalTokens() > pu.totalTokens()
                || cu.inputTokens() > pu.inputTokens()
                || cu.outputTokens() > pu.outputTokens()
                || cu.cacheReadTokens() > pu.cacheReadTokens()
                || cu.cacheWriteTokens() > pu.cacheWriteTokens()
                || cu.reasoningTokens() > pu.reasoningTokens()) {
            return true;
        }
        MoneyAmount currentCost = current.estimatedCost();
        MoneyAmount persistedCost = persisted.estimatedCost();
        return currentCost != null
                && (persistedCost == null
                        || (currentCost.currency().equals(persistedCost.currency())
                                && currentCost.isGreaterThan(persistedCost)));
    }

    /** Synchronously verifies segment execution ownership before entering a billable provider call. */
    private void verifySegmentOwnershipOrConflict(SegmentState segment, String stage) {
        if (segment.lease.isFenceLost()
                || segment.lease.currentFence().isExpiredAt(deps.clock().instant())) {
            markLeaseExpiredAndAbort(segment, "Execution fence lost or expired during " + stage);
            throw new SessionConflictException(
                    segment.runKey.sessionId(),
                    "Execution fence lost or expired during " + stage + " for run "
                            + segment.runKey.runId());
        }
    }

    /** Marks a retryable registry outage without confusing it with permanent revocation. */
    private static final class TransientProfileResolutionException extends RuntimeException {
        private final JaException error;

        private TransientProfileResolutionException(JaException error) {
            super(error.getMessage(), error);
            this.error = error;
        }

        private JaException error() {
            return error;
        }
    }

    /** Returns a retryable resolver failure as a pause signal, preserving other failures. */
    private static RuntimeException profileResolutionError(JaException error) {
        return error.isRetryable() ? new TransientProfileResolutionException(error) : error;
    }

    /** Resolves the exact pinned definition and current active constraints for a new segment. */
    private ResolvedRunProfile resolveInitialProfile(
            RunHandle handle, RunProfileSnapshot snapshot) {
        ResolvedRunProfile bound = handle.resolvedProfile();
        RunProfile definition = bound != null && Objects.equals(bound.snapshot(), snapshot)
                ? bound.definition()
                : null;
        if (deps.profileResolver() != null) {
            Optional<RunProfile> pinned;
            try {
                pinned = deps.profileResolver().resolveForRecovery(
                        handle.runKey().sessionKey(),
                        snapshot.profileId(),
                        snapshot.version(),
                        snapshot.fingerprint());
            } catch (JaException error) {
                throw profileResolutionError(error);
            }
            if (pinned.isEmpty()) {
                throw JaException.executionRejected(
                        "Pinned run profile '" + snapshot.profileId() + "' version '"
                                + snapshot.version() + "' is missing or revoked");
            }
            definition = pinned.get();
            if (!RunFingerprints.matches(definition, snapshot)) {
                throw JaException.executionRejected(
                        "Pinned run profile fingerprint does not match the frozen snapshot");
            }
            RunProfile active = resolveActiveProfile(handle.runKey(), snapshot);
            return ResolvedRunProfile.from(
                    definition,
                    snapshot,
                    deps.approvalPolicy(),
                    deps.contextPolicy(),
                    deps.maxTurns(),
                    deps.profileCeiling(),
                    active);
        }
        if (definition != null) {
            return ResolvedRunProfile.from(
                    definition,
                    snapshot,
                    deps.approvalPolicy(),
                    deps.contextPolicy(),
                    deps.maxTurns(),
                    deps.profileCeiling());
        }
        return ResolvedRunProfile.fromSnapshot(
                snapshot,
                deps.approvalPolicy(),
                deps.contextPolicy(),
                deps.maxTurns(),
                deps.profileCeiling());
    }

    /** Resolves current active authorization, failing closed on absence or permanent errors. */
    private RunProfile resolveActiveProfile(RunKey runKey, RunProfileSnapshot snapshot) {
        Optional<RunProfile> active;
        try {
            active = deps.profileResolver().resolve(runKey.sessionKey(), snapshot.profileId());
        } catch (JaException error) {
            throw profileResolutionError(error);
        }
        return active.orElseThrow(() -> JaException.executionRejected(
                "Active run profile '" + snapshot.profileId() + "' is missing or revoked"));
    }

    /** Recomputes effective approval policy from the base layers after an active-profile change. */
    private RunProfile refreshActiveAuthorization(SegmentState segment) {
        RunProfile active = resolveActiveProfile(segment.runKey, segment.checkpoint.profile());
        segment.resolvedProfile = ResolvedRunProfile.from(
                segment.resolvedProfile.definition(),
                segment.checkpoint.profile(),
                deps.approvalPolicy(),
                deps.contextPolicy(),
                deps.maxTurns(),
                deps.profileCeiling(),
                active);
        return active;
    }

    /** Checks a candidate against the frozen snapshot, current ceiling, and active profile. */
    private void verifyModelAuthorization(SegmentState segment, ModelRef candidate) {
        if (!segment.checkpoint.profile().isModelAllowed(candidate)
                || !deps.profileCeiling().permitsModel(candidate)) {
            throw JaException.executionRejected(
                    "Model '" + candidate.model() + "' is no longer authorized for this run");
        }
        if (deps.profileResolver() != null) {
            RunProfile active = refreshActiveAuthorization(segment);
            if (!active.isModelAllowed(candidate)) {
                throw JaException.executionRejected(
                        "Model '" + candidate.model() + "' was revoked by the active profile");
            }
        }
    }

    /** Checks tool name and authoritative origin against frozen, ceiling, and active scopes. */
    private void verifyToolAuthorization(SegmentState segment, AgentTool tool) {
        String toolName = tool.definition().name();
        if (!segment.checkpoint.profile().permits(tool)
                || !deps.profileCeiling().permits(toolName, tool.origin())) {
            throw JaException.executionRejected(
                    "Tool '" + toolName + "' or its origin is no longer authorized for this run");
        }
        if (deps.profileResolver() != null) {
            RunProfile active = refreshActiveAuthorization(segment);
            if (!active.permits(tool)) {
                throw JaException.executionRejected(
                        "Tool '" + toolName + "' or its origin was revoked by the active profile");
            }
        }
    }

    /** Verifies every still-executable intent against the frozen, ceiling, and active scopes. */
    private void verifyIntentAuthorizations(
            SegmentState segment, List<ToolIntent> intents, ToolCatalog toolCatalog) {
        for (ToolIntent intent : intents) {
            if (intent.state().isTerminal() || intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                continue;
            }
            AgentTool tool = toolCatalog.find(intent.toolName()).orElse(null);
            if (tool != null) {
                verifyToolAuthorization(segment, tool);
            }
        }
    }

    /** Re-clamps the frozen turn cap against current runtime and ceiling limits. */
    private int effectiveMaxTurns(SegmentState segment) {
        int effective = Math.min(
                segment.resolvedProfile.effectiveMaxTurns(), deps.maxTurns());
        if (deps.profileCeiling().maxTurns() != null) {
            effective = Math.min(effective, deps.profileCeiling().maxTurns());
        }
        return effective;
    }

    /** Loads authoritative run, checkpoint, and session state and announces segment start or resume. */
    private SegmentState loadSegmentState(
            RunHandle handle,
            RunKey runKey,
            SegmentLease lease,
            CancellationTokenSource segmentCancel,
            long segmentStartNanos,
            ExecutionSegment executionSegment) {
        StoredRun storedRun = deps.runExecutionStore().findRun(runKey)
                .orElseThrow(() -> JaException.internalError(
                        "Stored run not found for key: " + runKey.runId(), null));
        handle.reconcilePendingCommandAck(storedRun.revision(), storedRun.state().isTerminal());
        if (storedRun.state().isTerminal()) {
            return null;
        }
        ExecutionFence activeFence = lease.currentFence();
        if (storedRun.fence() == null
                || !Objects.equals(storedRun.fence().ownerId(), activeFence.ownerId())
                || storedRun.fence().generation() != activeFence.generation()
                || storedRun.fence().isExpiredAt(deps.clock().instant())) {
            if (executionSegment != null
                    && isRecoverableAfterLeaseActivationFailure(runKey, activeFence)) {
                executionSegment.requestLeaseReacquireAfterExit();
            }
            LOGGER.warn(
                    "Stopping run segment {} because durable fence {} does not match active fence {}",
                    runKey.runId(),
                    storedRun.fence(),
                    activeFence);
            return null;
        }
        if (storedRun.state() == RunState.OUTCOME_UNKNOWN) {
            handle.transitionState(RunState.OUTCOME_UNKNOWN);
            return null;
        }
        if (storedRun.state() == RunState.SUSPENDED) {
            RunCheckpoint suspendedCheckpoint = deps.runExecutionStore().findCheckpoint(runKey).orElse(null);
            boolean cancelledBatch = suspendedCheckpoint != null
                    && suspendedCheckpoint.batchId() != null
                    && deps.suspensionStore().findBatch(runKey, suspendedCheckpoint.batchId())
                            .map(batch -> batch.state() == SuspensionState.CANCELLED)
                            .orElse(false);
            if (!cancelledBatch) {
                handle.transitionState(RunState.SUSPENDED);
                return null;
            }
        }
        RunCheckpoint checkpoint = deps.runExecutionStore().findCheckpoint(runKey)
                .orElseThrow(() -> JaException.internalError(
                        "Missing RunCheckpoint for active run: " + runKey.runId(), null));
        SessionReadView readView = deps.sessionStore().readActive(runKey.sessionKey());
        RunAccounting initialAccounting = mergeCarriedAccounting(
                checkpoint.accounting(),
                executionSegment == null ? null : executionSegment.seededInitialAccounting());
        ResolvedRunProfile resolvedProfile = resolveInitialProfile(handle, checkpoint.profile());
        SegmentState segment = new SegmentState(
                handle,
                runKey,
                readView.session(),
                storedRun,
                checkpoint,
                lease,
                segmentCancel,
                new BudgetTracker(
                        checkpoint.profile().budget(),
                        initialAccounting,
                        deps.costEstimator(),
                        deps.clock(),
                        storedRun.createdAt()),
                new LoopGuardEngine(checkpoint.profile().loopGuardPolicy()),
                segmentStartNanos,
                initialAccounting.activeDuration(),
                resolvedProfile,
                executionSegment);

        boolean resuming = lease.currentFence().generation() > 1L
                || checkpoint.phase() != ExecutionPhase.PREPARE_TURN
                || checkpoint.turnIndex() > 0;
        if (!storedRun.isCancelRequested() && handle.stopCause() == StopCause.RUNTIME_SHUTDOWN) {
            LOGGER.info(
                    "Skipping run segment {} start during runtime shutdown; checkpoint preserved",
                    runKey.runId());
            return null;
        }
        if (storedRun.state() == RunState.ACCEPTED) {
            RunCheckpoint updated =
                    withAccounting(checkpoint, segment.currentAccounting(), segment.run.revision() + 1L);
            // Admission already records the canonical "run.started" milestone; only append
            // "run.resumed" here so ordinary startup never duplicates start events.
            List<JournalEventDraft> transitionEvents = resuming
                    ? List.of(milestoneDraft(
                            "run.resumed",
                            null,
                            JsonObject.builder()
                                    .put("profileId", checkpoint.profile().profileId())
                                    .put("turnIndex", checkpoint.turnIndex())
                                    .build()))
                    : List.of();
            segment.commit(new RunCommit.AdvancePhase(
                    runKey,
                    segment.run.revision(),
                    segment.session.tipEntryId(),
                    segment.lease.currentFence(),
                    checkpoint.phase(),
                    RunState.RUNNING,
                    updated,
                    transitionEvents));
        }
        if (executionSegment != null) {
            executionSegment.markInitializationCompleted();
        }
        handle.transitionState(segment.run.state());
        if (resuming) {
            handle.emit(new AgentEvent.RunResumed(
                    runKey,
                    "Resumed at phase " + checkpoint.phase().name(),
                    checkpoint.turnIndex()));
        } else {
            handle.emit(new AgentEvent.RunStarted(runKey, checkpoint.profile().profileId()));
        }
        return segment;
    }

    /** Loops across orthogonal execution phases until terminal completion, block, or fence loss. */
    private void driveLoop(SegmentState segment) {
        try {
            PendingQueues restoredQueues = segment.checkpoint.queues();
            PendingMessageQueue.validate(
                    deps.pendingQueuePolicy(), restoredQueues.steering(), "Restored steering queue");
            PendingMessageQueue.validate(
                    deps.pendingQueuePolicy(), restoredQueues.followUp(), "Restored follow-up queue");
            while (!segment.finished && !segment.lease.isFenceLost()) {
                ExecutionPhase phase = segment.checkpoint.phase();
                switch (phase) {
                    case PREPARE_TURN -> handlePrepareTurn(segment);
                    case CALL_MODEL -> handleCallModel(segment);
                    case PREPARE_TOOLS -> handlePrepareTools(segment);
                    case EXECUTE_TOOLS -> handleExecuteTools(segment);
                    case FINALIZE_TURN -> handleFinalizeTurn(segment);
                    case FINALIZE_RUN -> {
                        handleFinalizeRun(segment);
                        return;
                    }
                    default -> throw JaException.internalError(
                            "Unsupported ExecutionPhase: " + phase, null);
                }
            }
        } catch (TransientProfileResolutionException transientFailure) {
            segment.finished = true;
            if (segment.executionSegment != null) {
                segment.executionSegment.requestLeaseReacquireAfterExit();
            }
            LOGGER.info(
                    "Pausing run {} after transient profile resolver failure: {}",
                    segment.runKey.runId(),
                    safeError(transientFailure.error().getMessage()));
            return;
        } catch (SessionConflictException conflict) {
            if (segment.executionSegment != null) {
                segment.executionSegment.requestLeaseReacquireAfterExit();
            }
            LOGGER.warn(
                    "Halting run {} after fence/revision conflict: {}",
                    segment.runKey.runId(),
                    safeError(conflict.getMessage()));
        } catch (ToolBatchExecutor.IntentPersistenceException persistenceFailure) {
            if (segment.lease.isFenceLost()) {
                LOGGER.warn(
                        "Halting run {} after losing execution fence", segment.runKey.runId());
                return;
            }
            LOGGER.warn(
                    "Parking run {} after tool intent persistence failure: {}",
                    segment.runKey.runId(),
                    safeError(persistenceFailure.getMessage()));
            tryParkOutcomeUnknownAndExit(segment, persistenceFailure);
        } catch (Throwable error) {
            if (segment.lease.isFenceLost()) {
                LOGGER.warn(
                        "Halting run {} after losing execution fence", segment.runKey.runId());
                return;
            }
            if (hasUnresolvedNonSafeRunningOrUnknownIntent(segment)) {
                LOGGER.warn(
                        "Parking run {} instead of finalizing due to unresolved in-flight intent: {}",
                        segment.runKey.runId(),
                        safeError(error.getMessage()));
                tryParkOutcomeUnknownAndExit(segment, error);
                return;
            }
            JaException failure = toJaException(error, segment.isCancelled());
            if (segment.isRuntimeShutdown() && failure.errorCode() == JaErrorCode.CANCELLED) {
                exitForRuntimeShutdown(segment);
                return;
            }
            if (failure.errorCode() == JaErrorCode.CANCELLED || segment.isCancelled()) {
                if (segment.isRuntimeShutdown()) {
                    exitForRuntimeShutdown(segment);
                    return;
                }
                segment.markCancelled(failure.getMessage());
            } else {
                segment.markFailed(failure);
            }
            safeFinalizeAfterError(segment);
        }
    }

    /**
     * Phase 1: enforces deadlines and turn limits, prepares queued steering/follow-up entries,
     * collects dynamic context contributions once per turn, runs proactive threshold compaction,
     * and advances checkpoint state to {@link ExecutionPhase#CALL_MODEL}.
     */
    private void handlePrepareTurn(SegmentState segment) {
        if (segment.isCancelled()) {
            if (segment.isRuntimeShutdown()) {
                exitForRuntimeShutdown(segment);
                return;
            }
            transitionToFinalizeCancelled(segment);
            return;
        }
        if (deps.profileResolver() != null) {
            // A retryable registry failure escapes as a pause signal; permanent revocation fails closed.
            refreshActiveAuthorization(segment);
        }
        segment.budgetTracker.checkDeadline(segment.currentActiveDuration());
        int turnIndex = segment.checkpoint.turnIndex();
        int turnLimit = effectiveMaxTurns(segment);
        if (turnIndex >= turnLimit) {
            throw JaException.budgetExceeded(
                    "Run exceeded maximum turn limit: " + turnLimit);
        }

        preparePendingTurnMessages(segment);
        SessionReadView persistedView = deps.sessionStore().readActive(segment.runKey.sessionKey());
        segment.session = persistedView.session();
        SessionReadView planningView = augmentWithPendingMessages(persistedView, segment.pendingTurnMessages);

        RunProfileSnapshot profile = segment.checkpoint.profile();
        ModelRef planningModel = segment.checkpoint.turn().model() != null
                ? segment.checkpoint.turn().model()
                : profile.defaultModel();
        // RequestPlanner resolves provider capabilities, so authorization must precede that lookup.
        verifyModelAuthorization(segment, planningModel);
        TurnContext turnContext = new TurnContext(
                segment.runKey.sessionKey(),
                segment.runKey,
                turnIndex,
                planningModel,
                profile.thinkingLevel(),
                Usage.ZERO,
                segment.budgetTracker.snapshot(segment.currentActiveDuration()).consumedUsage(),
                profile.profileId(),
                null,
                List.of());

        TurnCatalogSnapshot turnCatalog = ensureTurnCatalog(segment);
        if (segment.cachedContributions == null) {
            segment.cachedContributions = deps.requestPlanner()
                    .collectContributions(turnContext, segment.cancelToken, turnCatalog.contextContributors());
        }

        PlannedRequest planned = planTurnRequest(segment, turnContext, planningView, turnCatalog);
        if (segment.resolvedProfile.effectiveContextPolicy().autoEnabled()
                && !segment.thresholdCompactionAttempted
                && planned.estimatedUsage().exceedsTrigger()) {
            segment.thresholdCompactionAttempted = true;
            CompactionOutcome outcome = runCompaction(
                    segment,
                    CompactionTrigger.THRESHOLD,
                    CompactionRequest.threshold(),
                    planned);
            if (outcome.status() == CompactionStatus.CANCELLED || segment.isCancelled()) {
                if (segment.isRuntimeShutdown()) {
                    exitForRuntimeShutdown(segment);
                    return;
                }
                transitionToFinalizeCancelled(segment);
                return;
            }
            if (outcome.isApplied()) {
                commitCompaction(segment, outcome, CompactionTrigger.THRESHOLD, false);
                contextManager(segment).invalidateAnchor();
                SessionReadView refreshed = deps.sessionStore().readActive(segment.runKey.sessionKey());
                segment.session = refreshed.session();
                SessionReadView refreshedPlanning =
                        augmentWithPendingMessages(refreshed, segment.pendingTurnMessages);
                planned = planTurnRequest(segment, turnContext, refreshedPlanning, turnCatalog);
            }
        }

        segment.currentPlannedRequest = planned;
        segment.handle.emit(new AgentEvent.ContextUsageUpdated(segment.runKey, planned.estimatedUsage()));
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        segment.handle.emit(new AgentEvent.BudgetUpdated(segment.runKey, accounting, profile.budget()));

        TurnSnapshot nextTurn = new TurnSnapshot(
                turnIndex,
                segment.checkpoint.turn().attemptId(),
                planned.request().model(),
                planned.requestFingerprint(),
                false,
                segment.checkpoint.turn().overflowRecoveryAttempts(),
                planned.executableTools(),
                false);
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                ExecutionPhase.CALL_MODEL,
                turnIndex,
                segment.session.tipEntryId(),
                null,
                null,
                profile,
                nextTurn,
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        segment.commit(new RunCommit.AdvancePhase(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                ExecutionPhase.CALL_MODEL,
                segment.run.state(),
                nextCheckpoint,
                List.of(milestoneDraft(
                        "context.usage_updated",
                        null,
                        JsonObject.builder()
                                .put("effectiveInputTokens", planned.estimatedUsage().effectiveInputTokens())
                                .put("inputLimitTokens", planned.estimatedUsage().inputLimitTokens())
                                .build()))));
    }

    /**
     * Phase 2: iterates routed candidate models, streams output without stitching two attempts,
     * settles budget unconditionally, supports bounded reactive overflow compaction and pre-output
     * failover, and closes unexecuted calls on {@code LENGTH}/{@code ABORTED}/{@code ERROR}.
     */
    private void handleCallModel(SegmentState segment) {
        if (segment.isCancelled()) {
            if (segment.isRuntimeShutdown()) {
                exitForRuntimeShutdown(segment);
                return;
            }
            transitionToFinalizeCancelled(segment);
            return;
        }
        segment.budgetTracker.checkDeadline(segment.currentActiveDuration());
        PlannedRequest planned = ensurePlannedRequest(segment);
        RunProfileSnapshot profile = segment.checkpoint.profile();
        List<ModelRef> candidates = selectAuthorizedCandidates(segment, planned.request().model());
        OutputContract<?> contract = segment.handle.outputContract();

        String previousAttemptId = null;
        JaException lastError = null;
        for (int index = 0; index < candidates.size(); index++) {
            ModelRef candidate = candidates.get(index);
            boolean hasMoreCandidates = index + 1 < candidates.size();
            boolean retrySameCandidate = true;
            while (retrySameCandidate) {
                retrySameCandidate = false;
                if (segment.isCancelled()) {
                    if (segment.isRuntimeShutdown()) {
                        exitForRuntimeShutdown(segment);
                        return;
                    }
                    transitionToFinalizeCancelled(segment);
                    return;
                }
                String attemptId = "att-" + UUID.randomUUID();
                if (previousAttemptId != null) {
                    segment.handle.emit(new AgentEvent.DraftReset(
                            segment.runKey,
                            previousAttemptId,
                            attemptId,
                            lastError == null ? "Retrying model call" : safeError(lastError.getMessage())));
                }
                // Re-check live authorization before resolving or invoking each routed provider.
                verifyModelAuthorization(segment, candidate);
                ModelProvider provider = deps.providerRegistry().resolve(candidate);
                ModelCapabilities candidateCaps =
                        provider.capabilities(candidate).intersect(candidate.capabilities());
                segment.budgetTracker.checkDeadline(segment.currentActiveDuration());
                CompletionRequest outbound = buildOutboundRequest(
                        segment, planned, candidate, candidateCaps, contract);
                if (segment.lease.isFenceLost()
                        || segment.lease.currentFence().isExpiredAt(deps.clock().instant())) {
                    LOGGER.warn(
                            "Stopping model invocation for run {} because execution fence is lost or expired",
                            segment.runKey.runId());
                    markLeaseExpiredAndAbort(segment, "Execution fence lost or expired");
                    return;
                }
                BudgetReservation reservation = acquireModelReservation(segment, planned, outbound);

                long callStartNanos = System.nanoTime();
                AtomicBoolean visibleOutputEmitted = new AtomicBoolean(false);
                AtomicBoolean firstOutputSeen = new AtomicBoolean(false);
                AtomicBoolean deadlineExceeded = new AtomicBoolean(false);
                AtomicBoolean ttftExceeded = new AtomicBoolean(false);
                AtomicReference<AssistantMessage> doneMessage = new AtomicReference<>();
                AtomicReference<Throwable> sinkError = new AtomicReference<>();
                if (!segment.turnStartedEmitted) {
                    segment.handle.emit(new AgentEvent.TurnStarted(
                            segment.runKey, segment.checkpoint.turnIndex(), candidate));
                    segment.turnStartedEmitted = true;
                }
                segment.handle.emit(new AgentEvent.ModelCallStarted(
                        segment.runKey,
                        segment.checkpoint.turnIndex(),
                        attemptId,
                        candidate,
                        MODEL_PURPOSE_TURN));

                if (segment.lease.isFenceLost()
                        || segment.lease.currentFence().isExpiredAt(deps.clock().instant())) {
                    segment.budgetTracker.release(reservation);
                    markLeaseExpiredAndAbort(segment, "Execution fence lost or expired");
                    LOGGER.warn(
                            "Stopping model invocation for run {} before streaming because execution fence is lost or expired",
                            segment.runKey.runId());
                    return;
                }

                AssistantMessage assistant;
                try (CancellationTokenSource attemptCancel = new CancellationTokenSource();
                        AutoCloseable attemptLink = linkCancellation(segment.cancelToken, attemptCancel);
                        AutoCloseable deadlineTimer = scheduleBudgetDeadlineTimer(
                                segment, attemptCancel, deadlineExceeded);
                        AutoCloseable ttftTimer = scheduleTtftTimer(
                                attemptCancel, firstOutputSeen, ttftExceeded)) {
                    // Close the race between candidate selection and the actual provider call.
                    verifyModelAuthorization(segment, candidate);
                    assistant = executeModelStream(
                            segment,
                            provider,
                            outbound,
                            attemptId,
                            attemptCancel,
                            visibleOutputEmitted,
                            firstOutputSeen,
                            doneMessage,
                            sinkError);
                } catch (Throwable rawError) {
                    if (rawError instanceof SessionConflictException conflict) {
                        segment.budgetTracker.release(reservation);
                        segment.finished = true;
                        throw conflict;
                    }
                    if (rawError instanceof TransientProfileResolutionException transientFailure) {
                        // Authorization refresh is a pause boundary, not a provider failure.
                        segment.budgetTracker.release(reservation);
                        throw transientFailure;
                    }
                    Duration duration = elapsedSince(callStartNanos);
                    JaException error;
                    if (deadlineExceeded.get()) {
                        error = JaException.of(
                                JaErrorCode.BUDGET_EXCEEDED,
                                false,
                                null,
                                null,
                                "Run budget deadline exceeded during model call",
                                rawError);
                    } else if (ttftExceeded.get()) {
                        error = JaException.networkTimeout(
                                "Model call exceeded TTFT timeout of " + ttftTimeout, rawError);
                    } else {
                        error = toJaException(rawError, segment.isCancelled());
                    }
                    reconcileFailedReservation(segment, reservation, error, visibleOutputEmitted.get());
                    segment.handle.emit(new AgentEvent.ModelCallEnded(
                            segment.runKey,
                            segment.checkpoint.turnIndex(),
                            attemptId,
                            candidate,
                            MODEL_PURPOSE_TURN,
                            null,
                            duration,
                            null,
                            error));
                    if (deadlineExceeded.get()) {
                        throw error;
                    }
                    if (segment.isCancelled() || error.errorCode() == JaErrorCode.CANCELLED) {
                        throw error;
                    }
                    if (contract != null
                            && !segment.nativeFallbackUsed
                            && !visibleOutputEmitted.get()
                            && deps.structuredOutputCoordinator()
                                    .canFallbackFromNative(contract, candidateCaps, error)) {
                        segment.nativeFallbackUsed = true;
                        previousAttemptId = attemptId;
                        lastError = error;
                        retrySameCandidate = true;
                        continue;
                    }
                    if (!visibleOutputEmitted.get() && isContextOverflow(error)) {
                        if (tryReactiveOverflowCompaction(segment, planned, attemptId)) {
                            return;
                        }
                    }
                    lastError = error;
                    previousAttemptId = attemptId;
                    if (hasMoreCandidates && FallbackModelRouter.canFailover(error, visibleOutputEmitted.get())) {
                        break;
                    }
                    throw error;
                }

                Duration duration = elapsedSince(callStartNanos);
                RunAccounting accounting = segment.budgetTracker.settle(
                        reservation, candidate, assistant.usage(), 1, 0);
                recordProviderAnchor(segment, planned, candidate, assistant);
                ModelResponseCommit responseCommit =
                        commitSuccessfulModelResponse(segment, assistant, candidate, attemptId, accounting);
                // Emit MessageEnd before synthetic ToolExecutionEnd closes so live listeners receive
                // events in exact committed journal-cursor order without backfill discarding the
                // full assistant message.
                segment.handle.emit(
                        new AgentEvent.MessageEnd(segment.runKey, attemptId, assistant),
                        cursorForEvent(responseCommit.committed(), "message.end"));
                emitUnexecutedToolClosesAfterCommit(
                        segment, responseCommit.committed(), responseCommit.unexecutedClosedIntents());
                segment.handle.emit(new AgentEvent.ModelCallEnded(
                        segment.runKey,
                        segment.checkpoint.turnIndex(),
                        attemptId,
                        candidate,
                        MODEL_PURPOSE_TURN,
                        assistant.usage(),
                        duration,
                        assistant.stopReason().name(),
                        null));
                segment.handle.emit(new AgentEvent.BudgetUpdated(
                        segment.runKey, accounting, profile.budget()));
                return;
            }
        }
        if (lastError != null) {
            throw lastError;
        }
        throw JaException.executionRejected("No candidate model succeeded for run " + segment.runKey.runId());
    }

    /**
     * Phase 3: runs full-batch side-effect-free preflight. If any call requires suspension, commits
     * {@link RunCommit.PrepareToolBatch} before any side effect can run. Suspended batches clear
     * the lease and return cleanly; ordinary batches persist all intents and advance straight to
     * {@link ExecutionPhase#EXECUTE_TOOLS}.
     */
    private void handlePrepareTools(SegmentState segment) {
        AssistantMessage assistant = resolveCurrentAssistantMessage(segment);
        if (assistant == null || !assistant.hasToolCalls()) {
            advancePhaseOnly(segment, ExecutionPhase.FINALIZE_TURN, segment.run.state(), null);
            return;
        }
        if (segment.isCancelled()) {
            if (segment.isRuntimeShutdown()) {
                exitForRuntimeShutdown(segment);
                return;
            }
            closeUnexecutedBatchAndFinalize(segment, assistant, "Operation aborted", true);
            return;
        }
        TurnCatalogSnapshot turnCatalog = ensureTurnCatalog(segment);
        if (deps.profileResolver() != null) {
            refreshActiveAuthorization(segment);
        }
        // Preflight is side-effect free, but revoked tools must never reach approval creation.
        for (ToolCall call : assistant.toolCalls()) {
            AgentTool tool = turnCatalog.toolCatalog().find(call.name()).orElse(null);
            if (tool == null && AskUserTool.TOOL_NAME.equals(call.name())) {
                tool = AskUserTool.instance();
            }
            if (tool != null) {
                verifyToolAuthorization(segment, tool);
            }
        }
        String batchId = "batch-" + UUID.randomUUID();
        PreparedToolBatch prepared = deps.toolBatchPreflight().prepare(
                segment.runKey,
                segment.checkpoint.profile(),
                turnCatalog.toolCatalog(),
                assistant,
                batchId,
                segment.checkpoint.turn().executableTools(),
                segment.cancelToken,
                segment.resolvedProfile.effectiveApprovalPolicy());
        if (segment.lease.isFenceLost()) {
            return;
        }
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        boolean suspending = prepared.requiresSuspension();
        SuspensionBatch batch = suspending ? prepared.suspensionBatch().orElseThrow() : null;
        RunState targetState = suspending ? RunState.SUSPENDED : segment.run.state();
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                ExecutionPhase.EXECUTE_TOOLS,
                segment.checkpoint.turnIndex(),
                segment.session.tipEntryId(),
                segment.checkpoint.assistantEntryId(),
                prepared.batchId(),
                segment.checkpoint.profile(),
                segment.checkpoint.turn(),
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        List<JournalEventDraft> drafts = suspending
                ? List.of(
                        milestoneDraft(
                                "suspension.opened",
                                segment.checkpoint.assistantEntryId(),
                                JsonObject.builder()
                                        .put("batchId", batch.batchId())
                                        .put("itemCount", batch.items().size())
                                        .build()),
                        milestoneDraft(
                                "run.suspended",
                                segment.checkpoint.assistantEntryId(),
                                JsonObject.builder()
                                        .put("batchId", batch.batchId())
                                        .put("turnIndex", segment.checkpoint.turnIndex())
                                        .build()))
                : List.of(milestoneDraft(
                        "tool.batch_prepared",
                        segment.checkpoint.assistantEntryId(),
                        JsonObject.builder()
                                .put("batchId", prepared.batchId())
                                .put("intentCount", prepared.intents().size())
                                .build()));
        segment.commit(new RunCommit.PrepareToolBatch(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.of(List.of()),
                prepared.intents(),
                batch,
                targetState,
                ExecutionPhase.EXECUTE_TOOLS,
                nextCheckpoint,
                drafts));
        if (suspending) {
            segment.handle.emit(new AgentEvent.SuspensionOpened(segment.runKey, batch));
            segment.handle.emit(new AgentEvent.RunSuspended(
                    segment.runKey, batch.batchId(), segment.checkpoint.turnIndex()));
            segment.handle.transitionState(RunState.SUSPENDED);
            segment.finished = true;
        }
    }

    /**
     * Phase 4: loads authoritative intents and enforces run deadlines around each tool dispatch,
     * while preserving original order and blocking automatic advancement on {@code OUTCOME_UNKNOWN}.
     */
    private void handleExecuteTools(SegmentState segment) {
        String batchId = segment.checkpoint.batchId();
        if (batchId == null) {
            if (segment.isCancelled()) {
                if (segment.isRuntimeShutdown()) {
                    exitForRuntimeShutdown(segment);
                    return;
                }
                transitionToFinalizeCancelled(segment);
                return;
            }
            throw JaException.internalError(
                    "EXECUTE_TOOLS checkpoint is missing batchId for run " + segment.runKey.runId(),
                    null);
        }
        List<ToolIntent> batchIntents = deps.runExecutionStore().findIntents(segment.runKey, batchId);
        if (batchIntents.isEmpty()) {
            if (segment.isCancelled()) {
                if (segment.isRuntimeShutdown()) {
                    exitForRuntimeShutdown(segment);
                    return;
                }
                transitionToFinalizeCancelled(segment);
                return;
            }
            throw JaException.internalError(
                    "EXECUTE_TOOLS batch '" + batchId + "' has no persisted intents for run "
                            + segment.runKey.runId(),
                    null);
        }

        String consumedSuspensionBatchId = null;
        Optional<SuspensionBatch> suspensionOpt =
                deps.suspensionStore().findBatch(segment.runKey, batchId);
        if (suspensionOpt.isPresent()) {
            SuspensionBatch suspension = suspensionOpt.get();
            if (suspension.state() == SuspensionState.OPEN) {
                RunCheckpoint parkCheckpoint = withAccounting(
                        segment.checkpoint,
                        segment.budgetTracker.snapshot(segment.currentActiveDuration()),
                        segment.run.revision() + 1L);
                segment.commit(new RunCommit.AdvancePhase(
                        segment.runKey,
                        segment.run.revision(),
                        segment.session.tipEntryId(),
                        segment.lease.currentFence(),
                        ExecutionPhase.EXECUTE_TOOLS,
                        RunState.SUSPENDED,
                        parkCheckpoint,
                        List.of()));
                segment.handle.transitionState(RunState.SUSPENDED);
                segment.finished = true;
                return;
            }
            if (suspension.state() == SuspensionState.CANCELLED) {
                cancelUnresolvedBatchAndFinalize(segment, batchIntents);
                return;
            }
            if (suspension.state() == SuspensionState.READY) {
                // Direct input/child-wait answers also persist outcomes. Authorize before applying
                // them so a revocation cannot be bypassed through a non-dispatch resolution path.
                if (deps.profileResolver() != null) {
                    refreshActiveAuthorization(segment);
                }
                verifyIntentAuthorizations(
                        segment, batchIntents, ensureTurnCatalog(segment).toolCatalog());
                consumedSuspensionBatchId = suspension.batchId();
                batchIntents = applySuspensionAnswers(segment, batchIntents, suspension);
            }
        }

        if (segment.isCancelled()) {
            if (segment.isRuntimeShutdown()) {
                exitForRuntimeShutdown(segment);
                return;
            }
            cancelUnresolvedBatchAndFinalize(segment, batchIntents);
            return;
        }

        if (deps.profileResolver() != null) {
            refreshActiveAuthorization(segment);
        }
        ToolCatalog toolCatalog = ensureTurnCatalog(segment).toolCatalog();
        // Authorize every still-executable intent again after resume and before any dispatch.
        verifyIntentAuthorizations(segment, batchIntents, toolCatalog);
        ApprovalPolicy effectiveApprovalPolicy = segment.resolvedProfile.effectiveApprovalPolicy();
        batchIntents = enforceApprovalDefenseInDepth(
                segment,
                batchIntents,
                toolCatalog,
                suspensionOpt.orElse(null),
                effectiveApprovalPolicy);

        Set<Integer> confirmedDispatchedCalls = ConcurrentHashMap.newKeySet();
        Map<Integer, ToolIntent> intentByCallIndex = new LinkedHashMap<>();
        for (ToolIntent intent : batchIntents) {
            intentByCallIndex.put(intent.callIndex(), intent);
        }
        ToolBatchExecutor.IntentLifecycleListener lifecycle =
                durableIntentListener(segment, intentByCallIndex, confirmedDispatchedCalls);
        boolean authorized = !segment.isCancelled() && !segment.lease.isFenceLost();
        ToolExecutionPolicy execPolicy = segment.checkpoint.profile().toolExecutionPolicy();
        Map<Integer, Integer> executableAttempts =
                collectExecutableAttempts(
                        batchIntents,
                        toolCatalog,
                        execPolicy,
                        authorized,
                        effectiveApprovalPolicy);
        BudgetReservation toolReservation = null;
        if (!executableAttempts.isEmpty()) {
            try {
                toolReservation = segment.budgetTracker.reserveTools(executableAttempts.size());
            } catch (JaException budgetError) {
                if (budgetError.errorCode() == JaErrorCode.BUDGET_EXCEEDED) {
                    boolean parkedUnknown = closeIntentsOnBudgetExceeded(
                            segment, batchIntents, budgetError.getMessage());
                    if (parkedUnknown) {
                        return;
                    }
                }
                throw budgetError;
            }
        }
        ToolBatchExecutor.BatchOutcome outcome;
        try {
            outcome = deps.toolBatchExecutor().execute(
                    segment.runKey,
                    batchIntents,
                    toolCatalog,
                    execPolicy,
                    segment.cancelToken,
                    authorized,
                    (event, journalCursor) -> segment.handle.emit(event, journalCursor),
                    lifecycle,
                    () -> {
                        if (segment.lease.isFenceLost()
                                || segment.lease.currentFence().isExpiredAt(deps.clock().instant())) {
                            throw new ToolBatchExecutor.IntentFenceLostException(
                                    "Execution fence lost or expired during tool batch for run "
                                            + segment.runKey.runId(),
                                    null);
                        }
                        return segment.budgetTracker.remainingBudgetDuration(segment.currentActiveDuration());
                    },
                    effectiveApprovalPolicy);
        } catch (ToolBatchExecutor.IntentFenceLostException fenceLost) {
            segment.budgetTracker.release(toolReservation);
            LOGGER.info("Aborting tool batch execution after losing fence for run {}", segment.runKey);
            markLeaseExpiredAndAbort(segment, "Execution fence lost during tool batch");
            return;
        } catch (ToolBatchExecutor.IntentPersistenceException persistenceFailure) {
            // Union store-observed attempt increments with call indices confirmed committed inside
            // onRunning so a transient findIntents failure never zeroes out consumed budget.
            Set<Integer> dispatchedIndices = new java.util.HashSet<>(confirmedDispatchedCalls);
            try {
                for (ToolIntent intent : deps.runExecutionStore().findIntents(segment.runKey, batchId)) {
                    Integer priorAttempt = executableAttempts.get(intent.callIndex());
                    if (priorAttempt != null && intent.attempt() > priorAttempt) {
                        dispatchedIndices.add(intent.callIndex());
                    }
                }
            } catch (RuntimeException lookupError) {
                LOGGER.warn(
                        "Failed to reload batch '{}' intents for budget settlement on run {}; "
                                + "using confirmed dispatch tracking: {}",
                        batchId,
                        segment.runKey.runId(),
                        safeError(lookupError.getMessage()));
            }
            int executedCount = dispatchedIndices.size();
            if (toolReservation != null) {
                segment.budgetTracker.settle(toolReservation, null, Usage.ZERO, 0, executedCount);
            } else if (executedCount > 0) {
                segment.budgetTracker.settle(null, null, Usage.ZERO, 0, executedCount);
            }
            throw persistenceFailure;
        } catch (JaException budgetError) {
            if (budgetError.errorCode() != JaErrorCode.BUDGET_EXCEEDED) {
                segment.budgetTracker.release(toolReservation);
                throw budgetError;
            }
            int executedCount = confirmedDispatchedCalls.size();
            if (toolReservation != null) {
                segment.budgetTracker.settle(toolReservation, null, Usage.ZERO, 0, executedCount);
            } else if (executedCount > 0) {
                segment.budgetTracker.settle(null, null, Usage.ZERO, 0, executedCount);
            }
            List<ToolIntent> currentBatchIntents;
            try {
                currentBatchIntents = deps.runExecutionStore().findIntents(segment.runKey, batchId);
            } catch (RuntimeException lookupError) {
                LOGGER.warn(
                        "Failed to reload batch '{}' intents while closing run-budget rejection for run {}: {}",
                        batchId,
                        segment.runKey.runId(),
                        safeError(lookupError.getMessage()));
                throw budgetError;
            }
            boolean parkedUnknown = closeIntentsOnBudgetExceeded(
                    segment, currentBatchIntents, budgetError.getMessage());
            if (parkedUnknown) {
                return;
            }
            throw budgetError;
        } catch (Throwable error) {
            segment.budgetTracker.release(toolReservation);
            throw error;
        }
        if (segment.lease.isFenceLost()) {
            segment.budgetTracker.release(toolReservation);
            return;
        }

        if (outcome.hasOutcomeUnknown()) {
            // Settle dispatched calls before parking so manual reconciliation neither drops
            // consumed toolCalls budget nor double-counts the resolved intent on resume.
            RunAccounting accounting =
                    settleToolCalls(segment, toolReservation, outcome.intents(), executableAttempts);
            commitAndEmitRunOutcomeUnknown(
                    segment, ExecutionPhase.EXECUTE_TOOLS, batchId, outcome.intents(), accounting);
            return;
        }

        RunAccounting accounting =
                settleToolCalls(segment, toolReservation, outcome.intents(), executableAttempts);
        segment.budgetTracker.checkDeadline(segment.currentActiveDuration());
        accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        List<SessionEntry> resultEntries = buildMessageEntries(segment, outcome.messages());
        TurnSnapshot currentTurn = segment.checkpoint.turn();
        TurnSnapshot committedTurn = new TurnSnapshot(
                currentTurn.turnIndex(),
                currentTurn.attemptId(),
                currentTurn.model(),
                currentTurn.requestFingerprint(),
                currentTurn.visibleOutputEmitted(),
                currentTurn.overflowRecoveryAttempts(),
                currentTurn.executableTools(),
                outcome.terminate());
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                ExecutionPhase.FINALIZE_TURN,
                segment.checkpoint.turnIndex(),
                lastTip(resultEntries, segment.session.tipEntryId()),
                segment.checkpoint.assistantEntryId(),
                null,
                segment.checkpoint.profile(),
                committedTurn,
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        List<JournalEventDraft> commitEvents = buildToolBatchMilestones(
                segment, batchId, outcome.intents(), resultEntries);
        segment.commit(new RunCommit.CommitToolBatch(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.of(resultEntries),
                outcome.intents(),
                consumedSuspensionBatchId,
                ExecutionPhase.FINALIZE_TURN,
                nextCheckpoint,
                accounting,
                commitEvents));
        segment.lastToolResults = outcome.messages();
        segment.returnDirectRequested = outcome.terminate();
    }

    /**
     * Phase 5: executes loop-guard evaluation, recoverable {@code afterTurn} middleware decisions,
     * {@code returnDirect} checks, structured-output validation with bounded self-correction, and
     * Pi-style dual-queue draining (steering in inner loop, follow-up strictly on natural stop).
     */
    private void handleFinalizeTurn(SegmentState segment) {
        if (segment.isCancelled()) {
            if (segment.isRuntimeShutdown()) {
                exitForRuntimeShutdown(segment);
                return;
            }
            transitionToFinalizeCancelled(segment);
            return;
        }
        rehydrateTurnArtifactsIfMissing(segment);
        AssistantMessage assistant = segment.lastAssistantMessage;
        List<ToolResultMessage> toolResults = segment.lastToolResults == null
                ? List.of()
                : segment.lastToolResults;
        int turnIndex = segment.checkpoint.turnIndex();

        ModelRef turnModel = segment.checkpoint.turn().model() != null
                ? segment.checkpoint.turn().model()
                : segment.checkpoint.profile().defaultModel();
        OutputContract<?> contract = segment.handle.outputContract();
        boolean syntheticOutputTurn = contract != null
                && assistant != null
                && allSyntheticStructuredOutputCalls(assistant)
                && isToolFallbackStrategyActive(segment, turnModel, contract);
        RunAccounting accounting = segment.budgetTracker.recordTurnCompleted();
        List<UserMessage> steeringAdditions = new ArrayList<>();
        if (!syntheticOutputTurn) {
            evaluateLoopGuard(segment, assistant, toolResults, turnIndex, steeringAdditions);
        }

        TurnContext turnContext = new TurnContext(
                segment.runKey.sessionKey(),
                segment.runKey,
                turnIndex,
                turnModel,
                segment.checkpoint.profile().thinkingLevel(),
                segment.lastTurnUsage == null ? Usage.ZERO : segment.lastTurnUsage,
                accounting.consumedUsage(),
                segment.checkpoint.profile().profileId(),
                assistant,
                toolResults);

        boolean middlewareContinue = false;
        boolean middlewareStop = false;
        for (AgentMiddleware middleware : sortedMiddlewares) {
            Optional<TurnDecision> decision = middleware.afterTurn(turnContext);
            if (decision == null || decision.isEmpty()) {
                continue;
            }
            switch (decision.get()) {
                case TurnDecision.Stop ignored -> middlewareStop = true;
                case TurnDecision.Continue ignored -> middlewareContinue = true;
                default -> throw JaException.internalError(
                        "Unsupported TurnDecision: " + decision.get().getClass().getName(), null);
            }
        }

        OutputProgress nextOutputProgress = segment.checkpoint.output();
        AgentEvent.OutputCorrectionRequested correctionEvent = null;
        JournalEventDraft correctionDraft = null;
        boolean awaitingCorrection = false;
        if (contract != null && assistant != null && !segment.returnDirectRequested) {
            OutputCheckOutcome check = evaluateStructuredOutput(segment, assistant, contract);
            if (check.correctionMessage() != null) {
                steeringAdditions.add(check.correctionMessage());
                nextOutputProgress = check.updatedProgress();
                correctionEvent = check.correctionEvent();
                correctionDraft = check.correctionDraft();
                awaitingCorrection = true;
            }
        }

        if (assistant != null) {
            segment.handle.emit(new AgentEvent.TurnEnd(segment.runKey, turnIndex, assistant, toolResults));
        }

        PendingQueues currentQueues = segment.checkpoint.queues();
        List<UserMessage> mergedSteering = new ArrayList<>(currentQueues.steering());
        List<UserMessage> mergedFollowUp = new ArrayList<>(currentQueues.followUp());
        boolean innerToolContinuation = !toolResults.isEmpty()
                && !syntheticOutputTurn
                && !segment.returnDirectRequested
                && !middlewareStop;
        boolean internalContinuation = innerToolContinuation
                || awaitingCorrection
                || (middlewareContinue && !middlewareStop)
                || !steeringAdditions.isEmpty();
        PendingQueues peekedLive = PendingQueues.empty();
        boolean closedLiveBoundary = false;
        if (mergedSteering.isEmpty()) {
            boolean allowFollowUp = !internalContinuation && mergedFollowUp.isEmpty();
            boolean closeBoundaryIfEmpty = !internalContinuation
                    && mergedSteering.isEmpty()
                    && mergedFollowUp.isEmpty();
            peekedLive = segment.handle.peekPendingCommands(
                    deps.steeringMode(),
                    deps.followUpMode(),
                    allowFollowUp,
                    closeBoundaryIfEmpty);
            closedLiveBoundary = closeBoundaryIfEmpty
                    && peekedLive.steering().isEmpty()
                    && peekedLive.followUp().isEmpty();
            mergedSteering.addAll(peekedLive.steering());
            mergedFollowUp.addAll(peekedLive.followUp());
        }
        int peekedSteeringCount = peekedLive.steering().size();
        int peekedFollowUpCount = peekedLive.followUp().size();
        long preCommitRevision = segment.run.revision();
        boolean commitAttempted = false;
        try {
            mergedSteering.addAll(steeringAdditions);
            PendingMessageQueue.validate(
                    deps.pendingQueuePolicy(), mergedSteering, "Merged steering queue");
            PendingMessageQueue.validate(
                    deps.pendingQueuePolicy(), mergedFollowUp, "Merged follow-up queue");

            if (innerToolContinuation || awaitingCorrection || (middlewareContinue && !middlewareStop)) {
                PendingQueues nextQueues = new PendingQueues(mergedSteering, currentQueues.followUp());
                List<JournalEventDraft> turnDrafts = correctionDraft != null
                        ? List.of(correctionDraft)
                        : List.of();
                commitAttempted = true;
                CommitResult committed = advanceToNextTurn(
                        segment, turnIndex + 1, nextOutputProgress, nextQueues, accounting, turnDrafts);
                segment.handle.confirmPendingCommandsConsumed(peekedSteeringCount, peekedFollowUpCount);
                if (correctionEvent != null) {
                    segment.handle.emit(
                            correctionEvent,
                            cursorForEvent(committed, AgentEvent.eventType(correctionEvent)));
                }
                return;
            }
            if (!mergedSteering.isEmpty()) {
                PendingQueues nextQueues = new PendingQueues(mergedSteering, currentQueues.followUp());
                commitAttempted = true;
                advanceToNextTurn(
                        segment, turnIndex + 1, nextOutputProgress, nextQueues, accounting, List.of());
                segment.handle.confirmPendingCommandsConsumed(peekedSteeringCount, peekedFollowUpCount);
                return;
            }

            if (!mergedFollowUp.isEmpty()) {
                PendingQueues nextQueues = new PendingQueues(List.of(), mergedFollowUp);
                commitAttempted = true;
                advanceToNextTurn(
                        segment, turnIndex + 1, nextOutputProgress, nextQueues, accounting, List.of());
                segment.handle.confirmPendingCommandsConsumed(peekedSteeringCount, peekedFollowUpCount);
                return;
            }

            if (contract != null
                    && (segment.validatedStructuredValue == null
                            || (segment.validatedStructuredJson == null
                                    && !(segment.validatedStructuredValue instanceof JsonObject)))) {
                throw JaException.outputValidationFailed(
                        "Structured output contract '"
                                + contract.id()
                                + "' was not satisfied before run completion");
            }

            // Terminal outcome is already known here; commit FinishRun atomically without an
            // intermediate AdvancePhase(FINALIZE_RUN) crash window.
            commitAttempted = true;
            handleFinalizeRun(segment);
        } catch (RuntimeException error) {
            reconcilePeekedCommandsAfterError(
                    segment,
                    error,
                    commitAttempted,
                    closedLiveBoundary,
                    preCommitRevision,
                    peekedSteeringCount,
                    peekedFollowUpCount);
            throw error;
        }
    }

    /**
     * Reconciles peeked head commands after a turn-finalization error without dropping capacity
     * reservation or executing an ambiguously committed command twice.
     */
    private void reconcilePeekedCommandsAfterError(
            SegmentState segment,
            RuntimeException error,
            boolean commitAttempted,
            boolean closedLiveBoundary,
            long preCommitRevision,
            int peekedSteeringCount,
            int peekedFollowUpCount) {
        if (!closedLiveBoundary && peekedSteeringCount == 0 && peekedFollowUpCount == 0) {
            return;
        }
        if (!commitAttempted || error instanceof SessionConflictException) {
            if (closedLiveBoundary) {
                segment.handle.reopenPendingCommandBoundary();
            }
            return;
        }
        try {
            Optional<StoredRun> freshOpt = deps.runExecutionStore().findRun(segment.runKey);
            if (freshOpt.isPresent()) {
                StoredRun fresh = freshOpt.get();
                if (fresh.revision() > preCommitRevision || fresh.state().isTerminal()) {
                    segment.handle.confirmPendingCommandsConsumed(
                            peekedSteeringCount, peekedFollowUpCount);
                } else if (closedLiveBoundary) {
                    segment.handle.reopenPendingCommandBoundary();
                }
                return;
            }
        } catch (RuntimeException readError) {
            LOGGER.debug(
                    "Deferring ambiguous command consumption reconciliation for run {}: {}",
                    segment.runKey.runId(),
                    safeError(readError.getMessage()));
        }
        if (closedLiveBoundary || peekedSteeringCount > 0 || peekedFollowUpCount > 0) {
            segment.handle.deferPendingCommandAck(
                    preCommitRevision, peekedSteeringCount, peekedFollowUpCount, closedLiveBoundary);
        }
    }

    /**
     * Phase 6: settles final accounting, commits {@link RunCommit.FinishRun} releasing the session
     * write slot, and defers cursor-bearing completion until reconciliation can no longer steal it.
     */
    private void handleFinalizeRun(SegmentState segment) {
        RunState targetState = resolveTerminalState(segment);
        // RunState forbids direct RUNNING -> CANCELLED; only hop through CANCEL_REQUESTED when required.
        if (targetState == RunState.CANCELLED && !segment.run.state().canTransitionTo(RunState.CANCELLED)) {
            advancePhaseOnly(segment, ExecutionPhase.FINALIZE_RUN, RunState.CANCEL_REQUESTED, null);
        }
        if (!segment.run.state().canTransitionTo(targetState)) {
            LOGGER.warn(
                    "Cannot transition run {} from {} to {}; falling back to FAILED",
                    segment.runKey.runId(),
                    segment.run.state(),
                    targetState);
            targetState = RunState.FAILED;
        }
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        JaException failure;
        String errorCode;
        String errorMessage;
        if (targetState == RunState.COMPLETED) {
            failure = null;
            errorCode = null;
            errorMessage = null;
        } else if (segment.terminalFailure != null) {
            failure = segment.terminalFailure;
            errorCode = failure.code();
            errorMessage = safeError(failure.getMessage());
        } else if (targetState == RunState.CANCELLED) {
            String reason = defaultReason(
                    segment.terminationReason != null ? segment.terminationReason : segment.run.errorMessage(),
                    "Run cancelled");
            failure = JaException.cancelled(reason);
            errorCode = segment.run.errorCode() != null ? segment.run.errorCode() : failure.code();
            errorMessage = segment.run.errorMessage() != null
                    ? safeError(segment.run.errorMessage())
                    : safeError(failure.getMessage());
        } else {
            String reason = defaultReason(
                    segment.terminationReason != null ? segment.terminationReason : segment.run.errorMessage(),
                    "Run failed");
            failure = JaException.internalError(reason, null);
            errorCode = segment.run.errorCode() != null ? segment.run.errorCode() : failure.code();
            errorMessage = segment.run.errorMessage() != null
                    ? safeError(segment.run.errorMessage())
                    : safeError(failure.getMessage());
        }
        JsonObject terminalJson = targetState == RunState.COMPLETED
                ? (segment.validatedStructuredJson != null
                        ? segment.validatedStructuredJson
                        : (segment.validatedStructuredValue instanceof JsonObject jsonObject
                                ? jsonObject
                                : segment.run.terminalResultJson()))
                : null;
        ensureStructuredOutputSatisfiedForCompletion(segment, targetState, terminalJson);
        if (terminalJson == null) {
            terminalJson = RunTransitionRules.terminalizeManualCompactionMetadata(
                    segment.run.terminalResultJson(), targetState, errorMessage, false);
        }
        Instant completedAt = deps.clock().instant();
        StoredRun terminalRun = new StoredRun(
                segment.runKey,
                targetState,
                ExecutionPhase.FINALIZE_RUN,
                segment.run.revision(),
                null,
                segment.run.firstEntryId(),
                segment.checkpoint.assistantEntryId() != null
                        ? segment.checkpoint.assistantEntryId()
                        : segment.run.finalEntryId(),
                segment.checkpoint.profile(),
                accounting,
                segment.run.outputContractId(),
                segment.run.outputContractFingerprint(),
                segment.run.parentSessionId(),
                segment.run.parentRunId(),
                segment.run.subrunDepth(),
                errorCode,
                errorMessage,
                terminalJson,
                segment.run.createdAt(),
                completedAt,
                completedAt,
                RunTransitionRules.preserveCancellation(
                        segment.run.cancellation(), segment.lease.cancellationIntent()));

        AgentResult<Object> result = new AgentResult<>(
                segment.runKey,
                targetState,
                segment.lastAssistantMessage,
                targetState == RunState.COMPLETED ? segment.validatedStructuredValue : null,
                accounting.consumedUsage(),
                accounting,
                accounting.turnCount(),
                accounting.activeDuration(),
                failure,
                segment.terminationReason);

        JournalEventDraft terminalDraft = RunTransitionRules.terminalMilestoneDraft(
                targetState,
                errorCode,
                errorMessage,
                targetState == RunState.COMPLETED ? null : segment.terminationReason,
                null,
                null,
                segment.selectedOutputStrategy != null
                        ? segment.selectedOutputStrategy.name()
                        : null);
        segment.commit(new RunCommit.FinishRun(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.of(List.of()),
                terminalRun,
                errorCode,
                errorMessage,
                terminalJson,
                List.of(terminalDraft)));

        segment.handle.transitionState(targetState);
        Runnable completion = () -> {
            try {
                deps.admissionController().releaseRun(segment.runKey);
                segment.handle.complete(result);
            } finally {
                segment.handle.clearTerminalPublicationPending();
            }
        };
        if (segment.executionSegment == null) {
            completion.run();
        } else {
            segment.handle.markTerminalPublicationPending();
            segment.executionSegment.afterExit(completion);
        }
        segment.finished = true;
    }

    /**
     * Enforces the typed terminalization invariant at the single {@code COMPLETED} boundary so
     * ordinary execution, direct-return tool termination ({@code returnDirect} /
     * {@code ToolResult.terminate()}), and recovery can never persist a completed contract-bound
     * run without its required durable JSON payload.
     */
    private static void ensureStructuredOutputSatisfiedForCompletion(
            SegmentState segment, RunState targetState, JsonObject terminalJson) {
        if (targetState != RunState.COMPLETED) {
            return;
        }
        OutputContract<?> contract = segment.handle.outputContract();
        String requiredContractId = contract != null ? contract.id() : segment.run.outputContractId();
        if (requiredContractId == null) {
            return;
        }
        if (terminalJson == null || (contract != null && segment.validatedStructuredValue == null)) {
            throw JaException.outputValidationFailed(
                    "Structured output contract '"
                            + requiredContractId
                            + "' was not satisfied before run completion");
        }
    }

    /** Selects persisted checkpoint messages without consuming any live session queue a second time. */
    private void preparePendingTurnMessages(SegmentState segment) {
        if (!segment.pendingTurnMessages.isEmpty()) {
            return;
        }
        PendingQueues queues = segment.checkpoint.queues();
        if (!queues.steering().isEmpty()) {
            segment.pendingTurnMessages = queues.steering();
            segment.consumingFollowUp = false;
            return;
        }
        if (!queues.followUp().isEmpty()) {
            segment.pendingTurnMessages = queues.followUp();
            segment.consumingFollowUp = true;
        }
    }

    /** Appends uncommitted turn messages onto an in-memory read view solely for accurate planning. */
    private SessionReadView augmentWithPendingMessages(
            SessionReadView baseView, List<UserMessage> pending) {
        if (pending.isEmpty()) {
            return baseView;
        }
        List<SessionEntry> combined = new ArrayList<>(baseView.activeEntries());
        String parentId = baseView.session().tipEntryId();
        long revision = baseView.session().version();
        Instant now = deps.clock().instant();
        for (UserMessage message : pending) {
            revision++;
            String entryId = "pending-" + UUID.randomUUID();
            combined.add(SessionEntry.message(
                    entryId, baseView.session().sessionId(), parentId, revision, message, now));
            parentId = entryId;
        }
        return new SessionReadView(baseView.session(), baseView.boundary(), combined, baseView.revision());
    }

    /** Invokes {@link RequestPlanner} reusing cached contributions so replans never double-fetch. */
    private PlannedRequest planTurnRequest(
            SegmentState segment,
            TurnContext turnContext,
            SessionReadView planningView,
            TurnCatalogSnapshot turnCatalog) {
        OutputContract<?> contract = segment.handle.outputContract();
        long schemaTokens = contract == null
                ? 0L
                : Math.max(1L, StructuredOutputJson.canonical(contract.schema()).length() / 4L);
        RunProfileSnapshot profile = segment.checkpoint.profile();
        Double effectiveTemperature = profile.temperature() != null
                ? profile.temperature()
                : segment.handle.temperature();
        Integer effectiveMaxTokens = profile.maxTokens() != null
                ? profile.maxTokens()
                : segment.handle.maxTokens();
        TurnPlanningInput input = new TurnPlanningInput(
                turnContext,
                profile,
                planningView,
                turnCatalog.toolCatalog(),
                segment.handle.systemPrompt(),
                turnCatalog.promptSections(),
                segment.cachedContributions,
                null,
                null,
                effectiveTemperature,
                effectiveMaxTokens,
                schemaTokens,
                segment.cancelToken);
        PlannedRequest planned = deps.requestPlanner().prepare(
                input, contextManager(segment), turnCatalog.contextContributors());
        // TurnPlanner and ModelRouter are untrusted narrowing hooks. Re-check their actual
        // output before the planned request can reach a provider stream or tool preflight.
        try {
            verifyModelAuthorization(segment, planned.request().model());
            for (var definition : planned.request().tools()) {
                AgentTool tool = turnCatalog.toolCatalog().find(definition.name()).orElse(null);
                if (tool != null) {
                    verifyToolAuthorization(segment, tool);
                }
            }
            return planned;
        } catch (RuntimeException error) {
            // Planner reservations are owned by this segment; do not leak them when live
            // authorization rejects the planned route or a transient resolver pauses the run.
            if (planned.budgetReservation() != null) {
                segment.budgetTracker.release(planned.budgetReservation());
            }
            throw error;
        }
    }

    /** Rebuilds the {@link PlannedRequest} when a segment recovers directly into {@code CALL_MODEL}. */
    private PlannedRequest ensurePlannedRequest(SegmentState segment) {
        if (segment.currentPlannedRequest != null) {
            return segment.currentPlannedRequest;
        }
        preparePendingTurnMessages(segment);
        SessionReadView persistedView = deps.sessionStore().readActive(segment.runKey.sessionKey());
        segment.session = persistedView.session();
        SessionReadView planningView = augmentWithPendingMessages(persistedView, segment.pendingTurnMessages);
        RunProfileSnapshot profile = segment.checkpoint.profile();
        ModelRef model = segment.checkpoint.turn().model() != null
                ? segment.checkpoint.turn().model()
                : profile.defaultModel();
        if (deps.profileResolver() != null) {
            refreshActiveAuthorization(segment);
        }
        verifyModelAuthorization(segment, model);
        TurnContext turnContext = new TurnContext(
                segment.runKey.sessionKey(),
                segment.runKey,
                segment.checkpoint.turnIndex(),
                model,
                profile.thinkingLevel(),
                Usage.ZERO,
                segment.budgetTracker.snapshot(segment.currentActiveDuration()).consumedUsage(),
                profile.profileId(),
                null,
                List.of());
        TurnCatalogSnapshot turnCatalog = ensureTurnCatalog(segment);
        if (segment.cachedContributions == null) {
            segment.cachedContributions = deps.requestPlanner()
                    .collectContributions(turnContext, segment.cancelToken, turnCatalog.contextContributors());
        }
        PlannedRequest planned = planTurnRequest(segment, turnContext, planningView, turnCatalog);
        segment.currentPlannedRequest = planned;
        return planned;
    }

    /** Captures one atomic extension view per turn so tools, sections, and contributors stay aligned. */
    private TurnCatalogSnapshot ensureTurnCatalog(SegmentState segment) {
        if (segment.turnCatalogSnapshot == null) {
            segment.turnCatalogSnapshot = segment.handle.captureTurnCatalog();
        }
        return segment.turnCatalogSnapshot;
    }

    /** Returns the per-session {@link ContextManager} when provided, falling back to engine default. */
    private ContextManager contextManager(SegmentState segment) {
        ContextManager sessionManager = segment.handle.contextManager();
        return sessionManager != null ? sessionManager : deps.contextManager();
    }

    /**
     * Checks run time deadlines before invoking compaction and delegates per-chunk budget
     * reservation and settlement to the strategy via {@link BudgetTracker} so billable summary
     * calls are priced and capped against their concrete summary {@link ModelRef}.
     *
     * <p>Custom {@link CompactionStrategy} implementations that perform model calls must reserve
     * and settle against the supplied {@code BudgetReserver}; {@code DefaultCompactionStrategy}
     * handles this automatically when wired with {@code ModelSummaryGenerator}.
     */
    private CompactionOutcome runCompaction(
            SegmentState segment,
            CompactionTrigger trigger,
            CompactionRequest request,
            PlannedRequest planned) {
        ContextUsage usage = planned.estimatedUsage();
        long fixedTokens = usage.systemTokens() + usage.toolSchemaTokens() + usage.responseSchemaTokens();
        segment.budgetTracker.checkDeadline(segment.currentActiveDuration());
        segment.handle.emit(new AgentEvent.ContextCompactionStarted(
                segment.runKey, trigger, usage.effectiveInputTokens()));
        SessionTree tree = deps.sessionStore().readTree(segment.runKey.sessionKey());
        long modelCallsBefore = segment.budgetTracker.snapshot(segment.currentActiveDuration()).modelCalls();
        Instant deadlineInstant = effectiveDeadlineInstant(segment);
        AtomicBoolean deadlineExceeded = new AtomicBoolean(false);
        CompactionOutcome outcome;
        segment.budgetTracker.attachOwnershipGuard(
                () -> verifySegmentOwnershipOrConflict(segment, "compaction"));
        try (CancellationTokenSource compactionCancel = new CancellationTokenSource();
                AutoCloseable link = linkCancellation(segment.cancelToken, compactionCancel);
                AutoCloseable deadlineTimer = scheduleBudgetDeadlineTimer(
                        segment, compactionCancel, deadlineExceeded)) {
            outcome = deps.compactionStrategy().compact(
                    tree,
                    segment.resolvedProfile.effectiveContextPolicy(),
                    request,
                    fixedTokens,
                    usage.effectiveInputTokens(),
                    usage.source(),
                    segment.budgetTracker,
                    deadlineInstant,
                    ttftTimeout,
                    compactionCancel);
        } catch (SessionConflictException conflict) {
            RunAccounting partial = segment.budgetTracker.snapshot(segment.currentActiveDuration());
            RunAccounting persisted = segment.checkpoint.accounting();
            if (segment.executionSegment != null
                    && (partial.modelCalls() > persisted.modelCalls()
                            || partial.consumedUsage().totalTokens() > persisted.consumedUsage().totalTokens()
                            || (partial.unknownUsagePresent() && !persisted.unknownUsagePresent()))) {
                segment.executionSegment.recordSettledAccounting(partial);
            }
            throw conflict;
        } catch (JaException error) {
            if (deadlineExceeded.get()) {
                throw JaException.of(
                        JaErrorCode.BUDGET_EXCEEDED,
                        false,
                        null,
                        null,
                        "Run budget deadline exceeded during compaction",
                        error);
            }
            throw error;
        } catch (Exception error) {
            if (deadlineExceeded.get()) {
                throw JaException.of(
                        JaErrorCode.BUDGET_EXCEEDED,
                        false,
                        null,
                        null,
                        "Run budget deadline exceeded during compaction",
                        error);
            }
            throw JaException.internalError("Failed to manage compaction lifecycle", error);
        } finally {
            segment.budgetTracker.attachOwnershipGuard(null);
        }
        // Only record summary usage when the strategy did not already reserve/settle against the tracker
        // (legacy 7-arg CompactionStrategy implementations), avoiding double-charging ModelSummaryGenerator.
        if (segment.budgetTracker.snapshot(segment.currentActiveDuration()).modelCalls() == modelCallsBefore
                && outcome.summaryUsage() != null
                && outcome.summaryUsage().totalTokens() > 0) {
            segment.budgetTracker.recordCompactionUsage(planned.request().model(), outcome.summaryUsage());
        }
        segment.handle.emit(new AgentEvent.ContextCompactionEnded(segment.runKey, trigger, outcome));
        if (deadlineExceeded.get()) {
            throw JaException.budgetExceeded("Run budget deadline exceeded during compaction");
        }
        return outcome;
    }

    /** Persists an applied compaction boundary and optionally increments overflow recovery count. */
    private void commitCompaction(
            SegmentState segment,
            CompactionOutcome outcome,
            CompactionTrigger trigger,
            boolean overflowRecovery) {
        Instant now = deps.clock().instant();
        String entryId = "cmp-" + UUID.randomUUID();
        SessionEntry compactionEntry = SessionEntry.compaction(
                entryId,
                segment.session.sessionId(),
                segment.session.tipEntryId(),
                segment.session.version() + 1L,
                outcome.payload(),
                now);
        TurnSnapshot currentTurn = segment.checkpoint.turn();
        TurnSnapshot nextTurn = overflowRecovery
                ? new TurnSnapshot(
                        currentTurn.turnIndex(),
                        currentTurn.attemptId(),
                        currentTurn.model(),
                        currentTurn.requestFingerprint(),
                        false,
                        currentTurn.overflowRecoveryAttempts() + 1,
                        currentTurn.executableTools(),
                        false)
                : currentTurn;
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                overflowRecovery ? ExecutionPhase.PREPARE_TURN : segment.checkpoint.phase(),
                segment.checkpoint.turnIndex(),
                entryId,
                segment.checkpoint.assistantEntryId(),
                segment.checkpoint.batchId(),
                segment.checkpoint.profile(),
                nextTurn,
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        segment.commit(new RunCommit.CommitCompaction(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.single(compactionEntry),
                nextCheckpoint,
                accounting,
                List.of(milestoneDraft(
                        "context.compaction_ended",
                        entryId,
                        JsonObject.builder()
                                .put("trigger", trigger.name())
                                .put("status", outcome.status().name())
                                .put("tokensBefore", outcome.payload().tokensBefore())
                                .put("tokensAfter", outcome.payload().tokensAfter())
                                .build()))));
    }

    /** Attempts bounded reactive compaction when the provider rejects a prompt as overflowing. */
    private boolean tryReactiveOverflowCompaction(
            SegmentState segment, PlannedRequest planned, String attemptId) {
        if (!segment.resolvedProfile.effectiveContextPolicy().overflowRecoveryEnabled()) {
            return false;
        }
        int attempts = segment.checkpoint.turn().overflowRecoveryAttempts();
        if (attempts >= segment.resolvedProfile.effectiveContextPolicy()
                .maxOverflowRecoveryAttempts()) {
            return false;
        }
        segment.handle.emit(new AgentEvent.DraftReset(
                segment.runKey,
                attemptId,
                "overflow-compact-" + (attempts + 1),
                "Context length exceeded; running reactive compaction"));
        CompactionOutcome outcome = runCompaction(
                segment, CompactionTrigger.OVERFLOW, CompactionRequest.overflow(), planned);
        if (outcome.status() == CompactionStatus.CANCELLED || segment.isCancelled()) {
            throw JaException.cancelled("Cancelled during overflow compaction");
        }
        if (!outcome.isApplied()) {
            return false;
        }
        commitCompaction(segment, outcome, CompactionTrigger.OVERFLOW, true);
        contextManager(segment).invalidateAnchor();
        RunCheckpoint backToPrepare = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                ExecutionPhase.PREPARE_TURN,
                segment.checkpoint.turnIndex(),
                segment.session.tipEntryId(),
                null,
                null,
                segment.checkpoint.profile(),
                segment.checkpoint.turn(),
                segment.budgetTracker.snapshot(segment.currentActiveDuration()),
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        segment.commit(new RunCommit.AdvancePhase(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                ExecutionPhase.PREPARE_TURN,
                segment.run.state(),
                backToPrepare,
                List.of()));
        segment.currentPlannedRequest = null;
        return true;
    }

    /** Selects deduplicated candidate models constrained to the frozen run profile ceiling. */
    private List<ModelRef> selectAuthorizedCandidates(SegmentState segment, ModelRef primary) {
        RunProfileSnapshot profile = segment.checkpoint.profile();
        List<ModelRef> routed = deps.modelRouter().selectCandidates(primary, profile.candidateModels());
        if (routed == null || routed.isEmpty()) {
            throw JaException.executionRejected(
                    "ModelRouter returned no candidates for profile '" + profile.profileId() + "'");
        }
        RunProfile active = deps.profileResolver() == null
                ? null
                : refreshActiveAuthorization(segment);
        List<ModelRef> allowed = new ArrayList<>(routed.size());
        for (ModelRef model : routed) {
            // Filter rather than accidentally falling back to a revoked router candidate.
            if (profile.isModelAllowed(model)
                    && deps.profileCeiling().permitsModel(model)
                    && (active == null || active.isModelAllowed(model))
                    && !allowed.contains(model)) {
                allowed.add(model);
            }
        }
        if (allowed.isEmpty()) {
            throw JaException.executionRejected(
                    "No routed model candidate is permitted by profile '" + profile.profileId() + "'");
        }
        return List.copyOf(allowed);
    }

    /**
     * Adapts the planned request for the selected candidate and captures its exact output strategy
     * before streaming, so later provider changes cannot reinterpret the response.
     */
    private CompletionRequest buildOutboundRequest(
            SegmentState segment,
            PlannedRequest planned,
            ModelRef candidate,
            ModelCapabilities candidateCaps,
            OutputContract<?> contract) {
        CompletionRequest base = planned.request().model().equals(candidate)
                ? planned.request()
                : CompletionRequest.Builder.from(planned.request()).model(candidate).build();
        segment.plannedOutputStrategy = null;
        if (contract != null) {
            OutputContract<?> effectiveContract = segment.nativeFallbackUsed
                    ? contract.withStrategy(OutputStrategyMode.TOOL_FALLBACK)
                    : contract;
            OutputAttempt attempt = new OutputAttempt(
                    segment.checkpoint.output().correctionAttempts(),
                    false,
                    segment.pendingOutputViolations);
            StructuredOutputStrategy strategy = deps.structuredOutputCoordinator()
                    .selectStrategy(effectiveContract, candidateCaps, !base.tools().isEmpty());
            segment.plannedOutputStrategy = strategy.mode();
            base = strategy instanceof ToolFallbackStrategy fallback
                    ? fallback.prepare(base, effectiveContract, attempt, candidateCaps)
                    : strategy.prepare(base, effectiveContract, attempt);
        }
        Instant deadlineInstant = effectiveDeadlineInstant(segment);
        if (deadlineInstant != null) {
            return CompletionRequest.Builder.from(base).deadline(deadlineInstant).build();
        }
        return base;
    }

    /** Computes the stricter effective deadline instant from wall-clock and active-duration budgets. */
    private Instant effectiveDeadlineInstant(SegmentState segment) {
        return segment.budgetTracker.remainingBudgetDuration(segment.currentActiveDuration())
                .map(remaining -> deps.clock().instant().plus(remaining))
                .orElse(null);
    }

    /** Reserves budget capacity using the concrete routed model when the planner did not attach one. */
    private BudgetReservation acquireModelReservation(
            SegmentState segment, PlannedRequest planned, CompletionRequest request) {
        if (planned.budgetReservation() != null) {
            return planned.budgetReservation();
        }
        long outputReserve = request.maxTokens() != null
                ? request.maxTokens()
                : segment.resolvedProfile.effectiveContextPolicy().budget().outputReserveTokens();
        return segment.budgetTracker.reserveModel(
                request.model(),
                planned.estimatedUsage().effectiveInputTokens(),
                outputReserve);
    }

    /**
     * Consumes a streaming completion synchronously via {@link ModelEventSink} so every ordered
     * delta, visible-output marker, and terminal event arrives before {@code result()} completes,
     * with zero drops on fast streams and immediate abort when deadline or TTFT fires.
     */
    private AssistantMessage executeModelStream(
            SegmentState segment,
            ModelProvider provider,
            CompletionRequest request,
            String attemptId,
            CancellationToken attemptCancellation,
            AtomicBoolean visibleOutputEmitted,
            AtomicBoolean firstOutputSeen,
            AtomicReference<AssistantMessage> doneMessage,
            AtomicReference<Throwable> sinkError) {
        AtomicBoolean messageStarted = new AtomicBoolean(false);
        ModelEventSink sink = event -> {
            if (event instanceof AssistantMessageEvent.Start start) {
                if (messageStarted.compareAndSet(false, true)) {
                    segment.handle.emit(new AgentEvent.MessageStart(
                            segment.runKey, attemptId, start.partial()));
                }
                return;
            }
            if (event instanceof AssistantMessageEvent.Done done) {
                doneMessage.set(done.message());
            } else if (event instanceof AssistantMessageEvent.Error errorEvent) {
                sinkError.set(errorEvent.cause());
            }
            if (EffectiveModelOutput.isEffectiveOutput(event)) {
                firstOutputSeen.set(true);
                // Keep Done/Error from marking visible output so pre-content failures still qualify
                // for retry, overflow compaction recovery, failover, and pre-bill reservation release.
                if (!(event instanceof AssistantMessageEvent.Done)
                        && !(event instanceof AssistantMessageEvent.Error)) {
                    visibleOutputEmitted.set(true);
                }
            }
            segment.handle.emit(new AgentEvent.MessageDelta(segment.runKey, attemptId, event));
        };
        if (segment.lease.isFenceLost()
                || segment.lease.currentFence().isExpiredAt(deps.clock().instant())) {
            markLeaseExpiredAndAbort(segment, "Execution fence lost or expired");
            throw new SessionConflictException(
                    segment.runKey.sessionId(),
                    "Execution fence lost or expired before provider invocation for run "
                            + segment.runKey.runId());
        }
        EventStream<AssistantMessageEvent, AssistantMessage> stream =
                provider.stream(request, attemptCancellation, sink);
        try {
            CompletableFuture<AssistantMessage> resultFuture = stream.result().toCompletableFuture();
            CompletableFuture<AssistantMessage> cancelGate = new CompletableFuture<>();
            AutoCloseable cancelReg = attemptCancellation.onCancel(() -> cancelGate.completeExceptionally(
                    JaException.cancelled(defaultReason(attemptCancellation.reason(), "Operation aborted"))));
            AssistantMessage result;
            try {
                result = CompletableFuture.anyOf(resultFuture, cancelGate)
                        .thenApply(AssistantMessage.class::cast)
                        .join();
            } finally {
                closeQuietly(cancelReg, "model attempt cancellation registration");
                if (attemptCancellation.isCancelled() && !resultFuture.isDone()) {
                    resultFuture.cancel(true);
                }
            }
            Throwable streamFailure = sinkError.get();
            if (streamFailure != null) {
                throw toJaException(streamFailure, attemptCancellation.isCancelled());
            }
            AssistantMessage effective = doneMessage.get() != null ? doneMessage.get() : result;
            if (!messageStarted.get() && effective != null) {
                segment.handle.emit(new AgentEvent.MessageStart(segment.runKey, attemptId, effective));
            }
            return effective;
        } finally {
            stream.close();
        }
    }

    /** Schedules an active cancellation timer for the stricter of deadline or maxActiveDuration. */
    private AutoCloseable scheduleBudgetDeadlineTimer(
            SegmentState segment,
            CancellationTokenSource target,
            AtomicBoolean deadlineExceeded) {
        Optional<Duration> remainingOpt =
                segment.budgetTracker.remainingBudgetDuration(segment.currentActiveDuration());
        if (remainingOpt.isEmpty()) {
            return () -> {
                // No active budget deadline configured.
            };
        }
        Duration remaining = remainingOpt.get();
        if (remaining.isZero() || remaining.isNegative()) {
            deadlineExceeded.set(true);
            target.cancel("Run budget deadline exceeded");
            throw JaException.budgetExceeded("Run budget deadline exceeded before outbound call");
        }
        long delayNanos = Math.max(1L, remaining.toNanos());
        ScheduledFuture<?> future = DEADLINE_SCHEDULER.schedule(() -> {
            deadlineExceeded.set(true);
            target.cancel("Run budget deadline exceeded");
        }, delayNanos, TimeUnit.NANOSECONDS);
        return () -> future.cancel(false);
    }

    /** Schedules an optional TTFT cancellation timer satisfied only by actual streamed output. */
    private AutoCloseable scheduleTtftTimer(
            CancellationTokenSource target,
            AtomicBoolean firstOutputSeen,
            AtomicBoolean ttftExceeded) {
        if (ttftTimeout == null) {
            return () -> {
                // TTFT timeout not configured.
            };
        }
        long delayNanos = Math.max(1L, ttftTimeout.toNanos());
        ScheduledFuture<?> future = DEADLINE_SCHEDULER.schedule(() -> {
            if (!firstOutputSeen.get()) {
                ttftExceeded.set(true);
                target.cancel("Model call exceeded TTFT timeout of " + ttftTimeout);
            }
        }, delayNanos, TimeUnit.NANOSECONDS);
        return () -> future.cancel(false);
    }

    /** Releases pre-send rejections and marks ambiguous in-flight failures as unknown usage. */
    private static void reconcileFailedReservation(
            SegmentState segment,
            BudgetReservation reservation,
            JaException error,
            boolean visibleOutputEmitted) {
        if (reservation == null) {
            return;
        }
        boolean definitivePreBillFailure = !visibleOutputEmitted && switch (error.errorCode()) {
            case INVALID_ARGUMENT,
                    UNAUTHORIZED,
                    EXECUTION_REJECTED,
                    RATE_LIMITED,
                    PROVIDER_NOT_FOUND,
                    UNSUPPORTED_MEDIA,
                    INVALID_ATTACHMENT,
                    ATTACHMENT_TOO_LARGE,
                    REQUEST_TOO_LARGE,
                    UNSUPPORTED_RESPONSE_FORMAT,
                    CONTEXT_LENGTH_EXCEEDED,
                    CLIENT_ERROR -> true;
            default -> false;
        };
        if (definitivePreBillFailure) {
            segment.budgetTracker.release(reservation);
        } else {
            segment.budgetTracker.markUnknown(reservation);
        }
    }

    /** Records provider prompt token count to calibrate future context estimates. */
    private void recordProviderAnchor(
            SegmentState segment,
            PlannedRequest planned,
            ModelRef model,
            AssistantMessage assistant) {
        if (assistant.usage() == null || Usage.ZERO.equals(assistant.usage())) {
            return;
        }
        contextManager(segment).recordProviderUsage(
                model,
                model.api(),
                planned.requestFingerprint(),
                segment.session.tipEntryId(),
                segment.session.version(),
                planned.estimatedUsage().latestCompactionEntryId(),
                planned.estimatedUsage().estimatedInputTokens(),
                assistant.usage());
    }

    /**
     * Atomically commits the response and pins strategy/correction policy so recovery does not
     * reinterpret a valid response using mutable runtime capabilities or contract configuration.
     */
    private ModelResponseCommit commitSuccessfulModelResponse(
            SegmentState segment,
            AssistantMessage assistant,
            ModelRef candidate,
            String attemptId,
            RunAccounting accounting) {
        List<Message> toAppend = new ArrayList<>(segment.pendingTurnMessages);
        int assistantOffset = toAppend.size();
        toAppend.add(assistant);

        OutputContract<?> contract = segment.handle.outputContract();
        OutputStrategyMode effectiveStrategy = contract == null
                ? null
                : segment.plannedOutputStrategy != null
                        ? segment.plannedOutputStrategy
                        : selectEffectiveOutputStrategy(segment, candidate, contract);
        if (effectiveStrategy != null) {
            segment.selectedOutputStrategy = effectiveStrategy;
        }
        boolean syntheticOutputOnly = contract != null
                && assistant.hasToolCalls()
                && allSyntheticStructuredOutputCalls(assistant)
                && effectiveStrategy == OutputStrategyMode.TOOL_FALLBACK;
        boolean unexecutedToolCalls = !syntheticOutputOnly
                && assistant.hasToolCalls()
                && (assistant.stopReason() == StopReason.LENGTH
                        || assistant.stopReason() == StopReason.ABORTED
                        || assistant.stopReason() == StopReason.ERROR);
        List<ToolResultMessage> closedResults = List.of();
        ExecutionPhase nextPhase;
        RunState targetState = segment.run.state();
        List<ToolIntent> unexecutedClosedIntents = List.of();
        if (syntheticOutputOnly) {
            Instant ackTime = deps.clock().instant();
            List<ToolResultMessage> acks = new ArrayList<>(assistant.toolCalls().size());
            for (ToolCall call : assistant.toolCalls()) {
                acks.add(new ToolResultMessage(
                        call.id(),
                        call.name(),
                        List.of(TextContent.of("Structured output received for validation")),
                        false,
                        ackTime,
                        Duration.ZERO));
            }
            closedResults = List.copyOf(acks);
            toAppend.addAll(closedResults);
            nextPhase = ExecutionPhase.FINALIZE_TURN;
        } else if (unexecutedToolCalls) {
            String reason = "Model stopped with " + assistant.stopReason().name()
                    + "; tool call was not executed";
            ToolBatchExecutor.BatchOutcome closed = deps.toolBatchExecutor().failNotExecuted(
                    segment.runKey, assistant, reason);
            unexecutedClosedIntents = closed.intents();
            closedResults = closed.messages();
            toAppend.addAll(closedResults);
            if (assistant.stopReason() == StopReason.ABORTED || segment.isCancelled()) {
                if (segment.isRuntimeShutdown()) {
                    nextPhase = ExecutionPhase.FINALIZE_TURN;
                } else {
                    nextPhase = ExecutionPhase.FINALIZE_RUN;
                    // Record CANCEL_REQUESTED on the response commit when RUNNING cannot jump straight to CANCELLED.
                    targetState = segment.run.state().canTransitionTo(RunState.CANCELLED)
                            ? segment.run.state()
                            : RunState.CANCEL_REQUESTED;
                    segment.markCancelled(reason);
                }
            } else {
                nextPhase = ExecutionPhase.FINALIZE_TURN;
            }
        } else if (assistant.hasToolCalls()) {
            nextPhase = ExecutionPhase.PREPARE_TOOLS;
        } else {
            nextPhase = ExecutionPhase.FINALIZE_TURN;
        }

        List<SessionEntry> entries = buildMessageEntries(segment, toAppend);
        String assistantEntryId = entries.get(assistantOffset).id();
        String newTip = entries.getLast().id();

        PendingQueues remainingQueues = segment.consumingFollowUp
                ? new PendingQueues(segment.checkpoint.queues().steering(), List.of())
                : new PendingQueues(List.of(), segment.checkpoint.queues().followUp());
        Set<String> executableTools = segment.currentPlannedRequest != null
                ? segment.currentPlannedRequest.executableTools()
                : segment.checkpoint.turn().executableTools();
        TurnSnapshot updatedTurn = new TurnSnapshot(
                segment.checkpoint.turnIndex(),
                attemptId,
                candidate,
                segment.checkpoint.turn().requestFingerprint(),
                true,
                segment.checkpoint.turn().overflowRecoveryAttempts(),
                executableTools,
                false);
        OutputProgress currentOutput = segment.checkpoint.output();
        Integer maxCorrectionAttempts = currentOutput.maxCorrectionAttempts() != null
                ? currentOutput.maxCorrectionAttempts()
                : contract == null ? null : contract.maxCorrectionAttempts();
        OutputProgress committedOutput = new OutputProgress(
                currentOutput.contractId(),
                currentOutput.contractFingerprint(),
                currentOutput.correctionAttempts(),
                effectiveStrategy,
                maxCorrectionAttempts);
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                nextPhase,
                segment.checkpoint.turnIndex(),
                newTip,
                assistantEntryId,
                null,
                segment.checkpoint.profile(),
                updatedTurn,
                accounting,
                committedOutput,
                remainingQueues);
        List<JournalEventDraft> responseEvents = new ArrayList<>();
        responseEvents.add(milestoneDraft(
                "message.end",
                assistantEntryId,
                JsonObject.builder()
                        .put("attemptId", attemptId)
                        .put("stopReason", assistant.stopReason().name())
                        .build()));
        responseEvents.addAll(buildUnexecutedToolCloseDrafts(unexecutedClosedIntents));
        CommitResult committed = segment.commit(new RunCommit.CommitModelResponse(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.of(entries),
                targetState,
                nextPhase,
                nextCheckpoint,
                accounting,
                responseEvents));
        segment.pendingTurnMessages = List.of();
        segment.consumingFollowUp = false;
        segment.lastAssistantMessage = assistant;
        segment.lastToolResults = closedResults;
        segment.lastTurnUsage = assistant.usage();
        return new ModelResponseCommit(committed, unexecutedClosedIntents);
    }

    /**
     * Defense-in-depth gate ensuring no non-terminal intent for an approval-required tool can
     * enter {@link ToolBatchExecutor} without an explicitly approved {@link ApprovalAnswer}.
     */
    private List<ToolIntent> enforceApprovalDefenseInDepth(
            SegmentState segment,
            List<ToolIntent> intents,
            ToolCatalog toolCatalog,
            SuspensionBatch suspension,
            ApprovalPolicy effectiveApprovalPolicy) {
        Map<String, SuspensionItem> itemsByIntentId = new LinkedHashMap<>();
        if (suspension != null) {
            for (SuspensionItem item : suspension.items()) {
                if (item.intentId() != null) {
                    itemsByIntentId.put(item.intentId(), item);
                }
            }
        }
        Instant now = deps.clock().instant();
        List<ToolIntent> checked = new ArrayList<>(intents.size());
        for (ToolIntent intent : intents) {
            if (intent.state().isTerminal() || intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                checked.add(intent);
                continue;
            }
            AgentTool tool = toolCatalog.find(intent.toolName()).orElse(null);
            if (tool == null) {
                // The executor applies the established missing-tool/unknown-outcome rules.
                checked.add(intent);
                continue;
            }
            String currentFingerprint = ToolBatchPreflight.computeToolFingerprint(
                    tool, effectiveApprovalPolicy);
            if (!effectiveApprovalPolicy.requiresApproval(tool)) {
                checked.add(intent);
                continue;
            }
            SuspensionItem item = itemsByIntentId.get(intent.intentId());
            Instant tightenedDeadline = tightenedApprovalDeadline(
                    suspension, item, intent.toolName(), effectiveApprovalPolicy);
            boolean expired = tightenedDeadline != null && !now.isBefore(tightenedDeadline);
            boolean fingerprintMatches = Objects.equals(intent.toolFingerprint(), currentFingerprint);
            boolean explicitlyApproved = item != null
                    && item.state() == ItemState.ANSWERED
                    && item.answer() instanceof ApprovalAnswer approval
                    && approval.approved()
                    && fingerprintMatches
                    && !expired;
            if (explicitlyApproved) {
                checked.add(intent);
                continue;
            }
            String reason;
            if (expired) {
                reason = "Approval for tool '" + intent.toolName()
                        + "' expired under the effective policy deadline";
            } else if (!fingerprintMatches) {
                reason = "Approval for tool '" + intent.toolName()
                        + "' is stale after the effective approval policy changed";
            } else {
                reason = "Tool '" + intent.toolName()
                        + "' requires explicit approval before execution";
            }
            if (intent.state() == ToolIntentState.RUNNING) {
                ToolIntent unknown = persistAndEmitOutcomeUnknown(
                        segment, intent, safeError(reason), now);
                checked.add(unknown);
            } else {
                ToolResult rejectedResult = ToolResult.error(safeError(reason));
                ToolIntent rejected = persistAndEmitToolClosed(
                        segment, intent, ToolIntentState.REJECTED, rejectedResult, now);
                checked.add(rejected);
            }
        }
        return checked;
    }

    /**
     * Caps an existing approval by both its original expiry and the currently effective timeout.
     * The batch creation timestamp is intentional: resuming must never restart or extend a wait.
     */
    private static Instant tightenedApprovalDeadline(
            SuspensionBatch batch,
            SuspensionItem item,
            String toolName,
            ApprovalPolicy effectiveApprovalPolicy) {
        if (batch == null || item == null || !(item.request() instanceof ApprovalRequest)) {
            return null;
        }
        Instant policyDeadline = batch.createdAt().plus(
                effectiveApprovalPolicy.timeoutFor(toolName));
        Instant originalDeadline = item.expiresAt();
        return originalDeadline == null || policyDeadline.isBefore(originalDeadline)
                ? policyDeadline
                : originalDeadline;
    }

    /** Translates resolved {@link SuspensionItem} payloads onto their linked {@link ToolIntent}s. */
    private List<ToolIntent> applySuspensionAnswers(
            SegmentState segment, List<ToolIntent> intents, SuspensionBatch batch) {
        Map<String, SuspensionItem> itemsByIntentId = new LinkedHashMap<>();
        for (SuspensionItem item : batch.items()) {
            if (item.intentId() != null) {
                itemsByIntentId.put(item.intentId(), item);
            }
        }
        List<ToolIntent> updated = new ArrayList<>(intents.size());
        Instant now = deps.clock().instant();
        for (ToolIntent intent : intents) {
            SuspensionItem item = itemsByIntentId.get(intent.intentId());
            if (item == null || intent.state().isTerminal()) {
                updated.add(intent);
                continue;
            }
            if (item.answer() instanceof ChildWaitResult childWait) {
                JsonObject summary = formatChildWaitResult(childWait);
                ToolResult waitResult = ToolResult.of(
                        List.of(TextContent.of(StructuredOutputJson.canonical(summary))),
                        summary,
                        false);
                ToolIntent succeeded = persistDirectResolution(segment, intent, waitResult, now);
                updated.add(succeeded);
                continue;
            }
            if (item.state() == ItemState.EXPIRED) {
                ToolResult expiredResult = ToolResult.error("Suspension expired before resolution");
                ToolIntent rejected = persistAndEmitToolClosed(
                        segment, intent, ToolIntentState.REJECTED, expiredResult, now);
                updated.add(rejected);
                continue;
            }
            if (item.state() == ItemState.CANCELLED) {
                ToolResult cancelledResult = ToolResult.error("Operation aborted");
                ToolIntent cancelled = persistAndEmitToolClosed(
                        segment, intent, ToolIntentState.CANCELLED, cancelledResult, now);
                updated.add(cancelled);
                continue;
            }
            if (item.answer() instanceof ApprovalAnswer approval) {
                if (!approval.approved() || item.state() == ItemState.DENIED) {
                    String reason = approval.reason().isBlank()
                            ? "Tool call denied by operator"
                            : "Tool call denied: " + approval.reason();
                    ToolResult denied = ToolResult.error(safeError(reason));
                    ToolIntent rejected = persistAndEmitToolClosed(
                            segment, intent, ToolIntentState.REJECTED, denied, now);
                    updated.add(rejected);
                } else {
                    updated.add(intent);
                }
                continue;
            }
            if (item.answer() instanceof InputSubmission input
                    && AskUserTool.TOOL_NAME.equals(intent.toolName())) {
                ToolResult userResult = ToolResult.of(
                        List.of(TextContent.of(StructuredOutputJson.canonical(input.values()))),
                        input.values(),
                        false);
                ToolIntent succeeded = persistDirectResolution(segment, intent, userResult, now);
                updated.add(succeeded);
                continue;
            }
            updated.add(intent);
        }
        return updated;
    }

    /**
     * Transitions direct suspension resolutions through {@code PREPARED -> RUNNING} with
     * {@code chargeToolBudget = false}.
     *
     * <p>{@code ask_user} and {@code wait_subtasks} do not dispatch external tools, so their
     * durable transition preserves the strict {@link ToolIntentState} fence without charging the
     * run's {@code maxToolCalls} budget.
     */
    private ToolIntent persistDirectResolution(
            SegmentState segment, ToolIntent intent, ToolResult result, Instant now) {
        if (intent.state() == ToolIntentState.PREPARED) {
            synchronized (segment.commitLock) {
                segment.commit(new RunCommit.RecordToolIntentRunning(
                        segment.runKey,
                        segment.run.revision(),
                        segment.session.tipEntryId(),
                        segment.lease.currentFence(),
                        intent.batchId(),
                        intent.callIndex(),
                        intent.attempt() + 1,
                        List.of(),
                        false));
            }
            intent = copyIntent(intent, ToolIntentState.RUNNING, intent.attempt() + 1, null, now);
        }
        return persistAndEmitToolClosed(segment, intent, ToolIntentState.SUCCEEDED, result, now);
    }

    /** Persists a terminal intent outcome and its {@code tool.execution_end} draft before live emit. */
    private ToolIntent persistAndEmitToolClosed(
            SegmentState segment,
            ToolIntent intent,
            ToolIntentState targetState,
            ToolResult result,
            Instant now) {
        JournalEventDraft endDraft = milestoneDraft(
                "tool.execution_end",
                null,
                AgentEventWireCodec.encodeToolExecutionEndPayload(
                        intent.toolCallId(),
                        intent.toolName(),
                        intent.executionKey(),
                        result));
        CommitResult committed = commitIntentResult(
                segment, intent, targetState, result, result, List.of(endDraft));
        ToolIntent updated = copyIntent(intent, targetState, intent.attempt(), result, result, now);
        segment.handle.emit(
                new AgentEvent.ToolExecutionEnd(
                        segment.runKey,
                        updated.toolCallId(),
                        updated.toolName(),
                        updated.executionKey(),
                        result),
                cursorForEvent(committed, "tool.execution_end"));
        return updated;
    }

    /** Persists an {@code OUTCOME_UNKNOWN} transition and canonical milestone before live emit. */
    private ToolIntent persistAndEmitOutcomeUnknown(
            SegmentState segment,
            ToolIntent intent,
            String reason,
            Instant now) {
        JournalEventDraft unknownDraft = RunTransitionRules.toolOutcomeUnknownDraft(
                intent.batchId(),
                intent.callIndex(),
                intent.toolCallId(),
                intent.toolName(),
                intent.executionKey(),
                reason);
        CommitResult committed = commitIntentResult(
                segment, intent, ToolIntentState.OUTCOME_UNKNOWN, null, null, List.of(unknownDraft));
        ToolIntent unknown = copyIntent(
                intent, ToolIntentState.OUTCOME_UNKNOWN, intent.attempt(), null, null, now);
        segment.handle.emit(
                new AgentEvent.ToolOutcomeUnknown(
                        segment.runKey,
                        unknown.batchId(),
                        unknown.callIndex(),
                        unknown.toolCallId(),
                        unknown.toolName(),
                        unknown.executionKey(),
                        reason),
                cursorForEvent(committed, "tool.outcome_unknown"));
        return unknown;
    }

    /** Commits one fenced {@link RunCommit.CommitToolIntentResult} carrying optional milestone drafts. */
    private CommitResult commitIntentResult(
            SegmentState segment,
            ToolIntent intent,
            ToolIntentState targetState,
            ToolResult result,
            ToolResult projectedResult,
            List<JournalEventDraft> events) {
        intent.state().transitionTo(targetState);
        synchronized (segment.commitLock) {
            return segment.commit(new RunCommit.CommitToolIntentResult(
                    segment.runKey,
                    segment.run.revision(),
                    segment.session.tipEntryId(),
                    segment.lease.currentFence(),
                    intent.batchId(),
                    intent.callIndex(),
                    targetState,
                    result,
                    events,
                    projectedResult));
        }
    }

    /**
     * Builds a synchronized lifecycle listener that checks the budget immediately before
     * {@code RUNNING} persistence.
     */
    private ToolBatchExecutor.IntentLifecycleListener durableIntentListener(
            SegmentState segment,
            Map<Integer, ToolIntent> originalIntents,
            Set<Integer> confirmedDispatchedCalls) {
        return new ToolBatchExecutor.IntentLifecycleListener() {
            @Override
            public void onRunning(ToolIntent runningIntent, int attempt) {
                if (segment.lease.isFenceLost()) {
                    throw new ToolBatchExecutor.IntentFenceLostException(
                            "Execution fence lost before starting tool '" + runningIntent.toolName() + "'");
                }
                ToolIntent original = originalIntents.get(runningIntent.callIndex());
                if (original != null) {
                    RunTransitionRules.verifyToolStartAllowed(segment.run, original);
                }
                try {
                    synchronized (segment.commitLock) {
                        if (original != null) {
                            RunTransitionRules.verifyToolStartAllowed(segment.run, original);
                        }
                        Optional<Duration> remainingDeadline = segment.budgetTracker
                                .remainingBudgetDuration(segment.currentActiveDuration());
                        if (remainingDeadline.isPresent()
                                && (remainingDeadline.get().isZero()
                                        || remainingDeadline.get().isNegative())) {
                            throw JaException.budgetExceeded("Run deadline exceeded before tool dispatch");
                        }
                        segment.commit(new RunCommit.RecordToolIntentRunning(
                                segment.runKey,
                                segment.run.revision(),
                                segment.session.tipEntryId(),
                                segment.lease.currentFence(),
                                runningIntent.batchId(),
                                runningIntent.callIndex(),
                                attempt,
                                List.of()));
                        confirmedDispatchedCalls.add(runningIntent.callIndex());
                    }
                } catch (SessionConflictException error) {
                    throw new ToolBatchExecutor.IntentFenceLostException(
                            "Failed to persist RUNNING intent due to fence/revision conflict for '"
                                    + runningIntent.toolName() + "'",
                            error);
                } catch (JaException error) {
                    if (error.errorCode() == JaErrorCode.CANCELLED
                            || error.errorCode() == JaErrorCode.BUDGET_EXCEEDED) {
                        throw error;
                    }
                    throw new ToolBatchExecutor.IntentPersistenceException(
                            "Failed to persist RUNNING intent for '" + runningIntent.toolName() + "'",
                            error);
                } catch (RuntimeException error) {
                    throw new ToolBatchExecutor.IntentPersistenceException(
                            "Failed to persist RUNNING intent for '" + runningIntent.toolName() + "'",
                            error);
                }
            }

            @Override
            public void onOutcome(ToolIntent updatedIntent) {
                onOutcome(updatedIntent, List.of());
            }

            @Override
            public CommitResult onOutcome(ToolIntent updatedIntent, List<JournalEventDraft> events) {
                if (segment.lease.isFenceLost()) {
                    throw new SessionConflictException(
                            segment.runKey.sessionKey().sessionId(),
                            "Execution fence lost before persisting outcome for tool '"
                                    + updatedIntent.toolName() + "'");
                }
                List<JournalEventDraft> drafts = events == null ? List.of() : events;
                try {
                    synchronized (segment.commitLock) {
                        return segment.commit(new RunCommit.CommitToolIntentResult(
                                segment.runKey,
                                segment.run.revision(),
                                segment.session.tipEntryId(),
                                segment.lease.currentFence(),
                                updatedIntent.batchId(),
                                updatedIntent.callIndex(),
                                updatedIntent.state(),
                                updatedIntent.result(),
                                drafts,
                                updatedIntent.projectedResult()));
                    }
                } catch (SessionConflictException error) {
                    throw new ToolBatchExecutor.IntentFenceLostException(
                            "Failed to persist outcome intent due to fence/revision conflict for '"
                                    + updatedIntent.toolName() + "'",
                            error);
                } catch (RuntimeException error) {
                    throw new ToolBatchExecutor.IntentPersistenceException(
                            "Failed to persist outcome intent for '" + updatedIntent.toolName() + "'",
                            error);
                }
            }
        };
    }

    /** Evaluates loop detection across the turn's tool calls and queues at most one warning hint. */
    private void evaluateLoopGuard(
            SegmentState segment,
            AssistantMessage assistant,
            List<ToolResultMessage> toolResults,
            int turnIndex,
            List<UserMessage> steeringAdditions) {
        if (assistant == null || toolResults.isEmpty()) {
            return;
        }
        List<ToolCall> calls = assistant.toolCalls();
        Map<String, ToolCall> byId = new LinkedHashMap<>();
        for (ToolCall call : calls) {
            byId.put(call.id(), call);
        }
        for (ToolResultMessage result : toolResults) {
            ToolCall call = byId.get(result.toolCallId());
            if (call == null) {
                continue;
            }
            LoopGuardDecision decision = segment.loopGuard.recordCall(
                    call.name(), call.arguments(), result.isError());
            switch (decision) {
                case LoopGuardDecision.Continue ignored -> {
                    // Normal progression.
                }
                case LoopGuardDecision.WarnAndSelfCorrect warn -> {
                    segment.handle.emit(new AgentEvent.LoopGuardTriggered(
                            segment.runKey, turnIndex, "SELF_CORRECT", warn.reason()));
                    steeringAdditions.add(UserMessage.text(warn.hint()));
                }
                case LoopGuardDecision.Terminate terminate -> {
                    segment.handle.emit(new AgentEvent.LoopGuardTriggered(
                            segment.runKey, turnIndex, "TERMINATE", terminate.reason()));
                    throw JaException.loopDetected(terminate.reason());
                }
                default -> throw JaException.internalError(
                        "Unsupported LoopGuardDecision: " + decision.getClass().getName(), null);
            }
        }
    }

    /**
     * Validates structured output or prepares a bounded correction request using checkpointed
     * strategy and correction policy when available, preserving the original turn's decisions.
     */
    private OutputCheckOutcome evaluateStructuredOutput(
            SegmentState segment, AssistantMessage assistant, OutputContract<?> contract) {
        OutputStrategyMode effectiveStrategy = selectEffectiveOutputStrategy(
                segment,
                segment.checkpoint.turn().model() != null
                        ? segment.checkpoint.turn().model()
                        : segment.checkpoint.profile().defaultModel(),
                contract);
        OutputContract<?> effectiveContract = contract.withStrategy(effectiveStrategy);
        StructuredOutputStrategy strategy = deps.structuredOutputCoordinator().strategyForMode(effectiveStrategy);
        segment.selectedOutputStrategy = effectiveStrategy;
        OutputCandidate candidate = strategy.extract(assistant, effectiveContract);
        if (candidate instanceof OutputCandidate.BusinessTools) {
            return new OutputCheckOutcome(null, segment.checkpoint.output(), null, null);
        }
        ValidationOutcome<?> outcome = outputValidator.validate(contract, candidate);
        if (outcome instanceof ValidationOutcome.Valid<?> valid) {
            segment.validatedStructuredValue = valid.value();
            segment.validatedStructuredJson = valid.jsonObject();
            segment.pendingOutputViolations = List.of();
            return new OutputCheckOutcome(null, segment.checkpoint.output(), null, null);
        }
        List<OutputViolation> violations = ((ValidationOutcome.Invalid<?>) outcome).violations();
        int used = segment.checkpoint.output().correctionAttempts();
        int maxAttempts = segment.checkpoint.output().maxCorrectionAttempts() != null
                ? segment.checkpoint.output().maxCorrectionAttempts()
                : contract.maxCorrectionAttempts();
        if (used < maxAttempts) {
            int nextAttempt = used + 1;
            String prompt = deps.structuredOutputCoordinator().formatCorrectionPrompt(violations);
            segment.pendingOutputViolations = violations;
            // Build both the live event and durable journal draft so correction counts survive
            // terminal checkpoint deletion and live emit only fires after AdvancePhase commits.
            AgentEvent.OutputCorrectionRequested event = new AgentEvent.OutputCorrectionRequested(
                    segment.runKey,
                    segment.checkpoint.turnIndex(),
                    nextAttempt,
                    maxAttempts,
                    contract.id(),
                    "Output failed contract validation; requesting correction");
            JsonObject.Builder payload = JsonObject.builder()
                    .put("turnIndex", event.turnIndex())
                    .put("attempt", event.attempt())
                    .put("maxAttempts", event.maxAttempts())
                    .put("reason", event.reason())
                    .put("strategyUsed", strategy.mode().name());
            if (event.contractId() != null) {
                payload.put("contractId", event.contractId());
            }
            JournalEventDraft correctionDraft = milestoneDraft(
                    AgentEvent.eventType(event), null, payload.build());
            OutputProgress updatedProgress = new OutputProgress(
                    contract.id(), contract.fingerprint(), nextAttempt, effectiveStrategy, maxAttempts);
            return new OutputCheckOutcome(
                    UserMessage.text(prompt), updatedProgress, event, correctionDraft);
        }
        throw JaException.outputValidationFailed(
                "Structured output validation failed after " + used + " correction attempt(s)");
    }

    /**
     * Advances checkpoint state to a fresh turn, preserving run-level correction policy while
     * clearing the prior turn's effective and planned strategies before the next outbound request.
     */
    private CommitResult advanceToNextTurn(
            SegmentState segment,
            int nextTurnIndex,
            OutputProgress outputProgress,
            PendingQueues nextQueues,
            RunAccounting accounting,
            List<JournalEventDraft> events) {
        OutputProgress nextTurnOutput = new OutputProgress(
                outputProgress.contractId(),
                outputProgress.contractFingerprint(),
                outputProgress.correctionAttempts(),
                null,
                outputProgress.maxCorrectionAttempts());
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                ExecutionPhase.PREPARE_TURN,
                nextTurnIndex,
                segment.session.tipEntryId(),
                null,
                null,
                segment.checkpoint.profile(),
                TurnSnapshot.initial(nextTurnIndex),
                accounting,
                nextTurnOutput,
                nextQueues);
        CommitResult committed = segment.commit(new RunCommit.AdvancePhase(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                ExecutionPhase.PREPARE_TURN,
                segment.run.state(),
                nextCheckpoint,
                events));
        segment.cachedContributions = null;
        segment.currentPlannedRequest = null;
        segment.turnCatalogSnapshot = null;
        segment.thresholdCompactionAttempted = false;
        segment.turnStartedEmitted = false;
        segment.lastToolResults = List.of();
        segment.returnDirectRequested = false;
        segment.validatedStructuredValue = null;
        segment.validatedStructuredJson = null;
        segment.plannedOutputStrategy = null;
        segment.selectedOutputStrategy = null;
        return committed;
    }

    /** Advances checkpoint phase without modifying conversation entries. */
    private void advancePhaseOnly(
            SegmentState segment, ExecutionPhase targetPhase, RunState targetState, String batchId) {
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                targetPhase,
                segment.checkpoint.turnIndex(),
                segment.session.tipEntryId(),
                segment.checkpoint.assistantEntryId(),
                batchId,
                segment.checkpoint.profile(),
                segment.checkpoint.turn(),
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        segment.commit(new RunCommit.AdvancePhase(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                targetPhase,
                targetState,
                nextCheckpoint,
                List.of()));
    }

    /**
     * Exits an active segment during graceful runtime shutdown without committing a business
     * {@code CANCELLED} terminal state. Non-safe in-flight tool intents are still parked in
     * {@link RunState#OUTCOME_UNKNOWN}; all other states remain recoverable for another instance.
     */
    private void exitForRuntimeShutdown(SegmentState segment) {
        if (segment.finished || segment.lease.isFenceLost()) {
            return;
        }
        if (hasUnresolvedNonSafeRunningOrUnknownIntent(segment)) {
            LOGGER.info(
                    "Parking run {} as OUTCOME_UNKNOWN during runtime shutdown due to unresolved in-flight intent",
                    segment.runKey.runId());
            tryParkOutcomeUnknownAndExit(
                    segment,
                    JaException.cancelled(
                            defaultReason(segment.handle.cancellation().reason(), "Runtime shutting down")));
            return;
        }
        LOGGER.info(
                "Exiting run segment {} cleanly for runtime shutdown at state={} phase={}; "
                        + "checkpoint preserved for recovery",
                segment.runKey.runId(),
                segment.run.state(),
                segment.checkpoint.phase());
        segment.finished = true;
    }

    /** Marks cancellation and commits terminal state directly when permitted by {@link RunState}. */
    private void transitionToFinalizeCancelled(SegmentState segment) {
        String reason = defaultReason(segment.handle.cancellation().reason(), "Operation aborted");
        segment.markCancelled(reason);
        handleFinalizeRun(segment);
    }

    /** Closes unexecuted tool calls from an assistant message before moving to finalize. */
    private void closeUnexecutedBatchAndFinalize(
            SegmentState segment, AssistantMessage assistant, String reason, boolean cancelled) {
        ToolBatchExecutor.BatchOutcome closed = deps.toolBatchExecutor().failNotExecuted(
                segment.runKey, assistant, reason);
        List<SessionEntry> entries = buildMessageEntries(segment, closed.messages());
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        ExecutionPhase nextPhase = cancelled ? ExecutionPhase.FINALIZE_RUN : ExecutionPhase.FINALIZE_TURN;
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                nextPhase,
                segment.checkpoint.turnIndex(),
                lastTip(entries, segment.session.tipEntryId()),
                segment.checkpoint.assistantEntryId(),
                null,
                segment.checkpoint.profile(),
                segment.checkpoint.turn(),
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        RunState targetState = cancelled
                ? (segment.run.state().canTransitionTo(RunState.CANCELLED)
                        ? segment.run.state()
                        : RunState.CANCEL_REQUESTED)
                : null;
        String errorCode = cancelled ? JaErrorCode.CANCELLED.code() : null;
        String errorMessage = cancelled ? safeError(defaultReason(reason, "Operation aborted")) : null;
        List<JournalEventDraft> closeDrafts = buildUnexecutedToolCloseDrafts(closed.intents());
        CommitResult committed = segment.commit(new RunCommit.CommitToolBatch(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.of(entries),
                closed.intents(),
                null,
                nextPhase,
                nextCheckpoint,
                accounting,
                closeDrafts,
                targetState,
                errorCode,
                errorMessage));
        emitUnexecutedToolClosesAfterCommit(segment, committed, closed.intents());
        if (cancelled) {
            segment.markCancelled(reason);
        }
        segment.lastToolResults = closed.messages();
    }

    /**
     * Closes non-terminal intents during cancellation; in-flight {@code RUNNING} intents whose tool
     * is missing or not read-only/{@code SAFE} transition to {@code OUTCOME_UNKNOWN} and park the
     * run instead of falsely reporting a clean cancellation or failure.
     */
    private void cancelUnresolvedBatchAndFinalize(
            SegmentState segment, List<ToolIntent> intents) {
        Instant now = deps.clock().instant();
        ToolCatalog toolCatalog = ensureTurnCatalog(segment).toolCatalog();
        String batchId = segment.checkpoint.batchId() != null && !segment.checkpoint.batchId().isBlank()
                ? segment.checkpoint.batchId()
                : (intents.isEmpty() ? "unknown" : intents.getFirst().batchId());
        List<ToolIntent> closedIntents = new ArrayList<>(intents.size());
        List<PendingToolClose> newlyClosed = new ArrayList<>();
        List<Message> closedMessages = new ArrayList<>(intents.size());
        boolean hasOutcomeUnknown = false;
        for (ToolIntent intent : intents) {
            if (intent.state().isTerminal()) {
                ToolResult existing = intent.effectiveProjectedResult() != null
                        ? intent.effectiveProjectedResult()
                        : ToolResult.error("Tool closed before cancellation");
                closedIntents.add(intent);
                closedMessages.add(new ToolResultMessage(
                        intent.toolCallId(),
                        intent.toolName(),
                        existing.content(),
                        existing.isError(),
                        now,
                        existing.duration()));
                continue;
            }
            if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                hasOutcomeUnknown = true;
                closedIntents.add(intent);
                continue;
            }
            if (intent.state() == ToolIntentState.RUNNING) {
                if (!isSafeToCloseInFlightIntent(
                        segment, intent, toolCatalog, segment.resolvedProfile.effectiveApprovalPolicy())) {
                    hasOutcomeUnknown = true;
                    String reason = "Operation aborted while unsafe in-flight tool '"
                            + intent.toolName() + "' was running; outcome may be unknown";
                    ToolIntent unknown = persistAndEmitOutcomeUnknown(
                            segment, intent, safeError(reason), now);
                    closedIntents.add(unknown);
                    continue;
                }
            }
            ToolResult error = ToolResult.error("Operation aborted");
            ToolIntentState targetState = intent.state() == ToolIntentState.RUNNING
                    ? ToolIntentState.FAILED
                    : ToolIntentState.CANCELLED;
            ToolIntent updated = copyIntent(intent, targetState, intent.attempt(), error, now);
            closedIntents.add(updated);
            newlyClosed.add(new PendingToolClose(intent, updated, error));
            closedMessages.add(new ToolResultMessage(
                    updated.toolCallId(),
                    updated.toolName(),
                    error.content(),
                    true,
                    now,
                    Duration.ZERO));
        }
        if (hasOutcomeUnknown) {
            for (PendingToolClose pending : newlyClosed) {
                persistAndEmitToolClosed(
                        segment, pending.original(), pending.updated().state(), pending.result(), now);
            }
            RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
            commitAndEmitRunOutcomeUnknown(
                    segment, ExecutionPhase.EXECUTE_TOOLS, batchId, closedIntents, accounting);
            return;
        }
        List<SessionEntry> entries = buildMessageEntries(segment, closedMessages);
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                ExecutionPhase.FINALIZE_RUN,
                segment.checkpoint.turnIndex(),
                lastTip(entries, segment.session.tipEntryId()),
                segment.checkpoint.assistantEntryId(),
                null,
                segment.checkpoint.profile(),
                segment.checkpoint.turn(),
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        RunState cancelState = segment.run.state().canTransitionTo(RunState.CANCELLED)
                ? segment.run.state()
                : RunState.CANCEL_REQUESTED;
        List<JournalEventDraft> endDrafts = buildToolCloseDrafts(newlyClosed);
        CommitResult committed = segment.commit(new RunCommit.CommitToolBatch(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.of(entries),
                closedIntents,
                null,
                ExecutionPhase.FINALIZE_RUN,
                nextCheckpoint,
                accounting,
                endDrafts,
                cancelState,
                JaErrorCode.CANCELLED.code(),
                "Operation aborted"));
        emitToolClosesAfterCommit(segment, committed, newlyClosed);
        segment.markCancelled("Operation aborted");
    }

    /** Finalizes a run atomically after an unexpected phase error if the fence is still owned. */
    private void safeFinalizeAfterError(SegmentState segment) {
        if (segment.finished || segment.lease.isFenceLost()) {
            return;
        }
        try {
            handleFinalizeRun(segment);
        } catch (SessionConflictException conflict) {
            if (segment.executionSegment != null) {
                segment.executionSegment.requestLeaseReacquireAfterExit();
            }
            LOGGER.warn(
                    "Unable to finalize run {} due to conflict: {}",
                    segment.runKey.runId(),
                    safeError(conflict.getMessage()));
        } catch (JaException error) {
            if (error.errorCode() == JaErrorCode.RUN_OUTCOME_UNKNOWN) {
                LOGGER.warn(
                        "Cannot finish run {} while an in-flight intent is unresolved; parking as OUTCOME_UNKNOWN",
                        segment.runKey.runId());
                tryParkOutcomeUnknownAndExit(segment, error);
                return;
            }
            throw error;
        }
    }

    /**
     * Parks every non-safe {@code RUNNING} intent in {@link ToolIntentState#OUTCOME_UNKNOWN} before
     * advancing the run to {@link RunState#OUTCOME_UNKNOWN}, so manual reconciliation can always
     * act on a consistent {@code (run=OUTCOME_UNKNOWN, intent=OUTCOME_UNKNOWN)} pair.
     *
     * <p>If no intent is in {@link ToolIntentState#OUTCOME_UNKNOWN} (e.g. a pre-dispatch
     * {@code RecordToolIntentRunning} failure leaving intents {@code PREPARED}), or if transitioning
     * an intent fails (e.g. persistent storage outage), exits without advancing the run so the
     * checkpoint and intents remain recoverable once storage returns.
     */
    private void tryParkOutcomeUnknownAndExit(SegmentState segment, Throwable cause) {
        if (segment.finished || segment.lease.isFenceLost()) {
            return;
        }
        try {
            if (segment.run.state() == RunState.OUTCOME_UNKNOWN) {
                segment.handle.transitionState(RunState.OUTCOME_UNKNOWN);
                segment.finished = true;
                return;
            }
            boolean hasUnknownIntent = false;
            List<ToolIntent> unknownIntents = new ArrayList<>();
            String batchId = segment.checkpoint.batchId();
            if (batchId != null && !batchId.isBlank()) {
                List<ToolIntent> intents = deps.runExecutionStore().findIntents(segment.runKey, batchId);
                ToolCatalog toolCatalog = ensureTurnCatalog(segment).toolCatalog();
                Instant now = deps.clock().instant();
                for (ToolIntent intent : intents) {
                    if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                        hasUnknownIntent = true;
                        unknownIntents.add(intent);
                    } else if (intent.state() == ToolIntentState.RUNNING
                            && !isSafeToCloseInFlightIntent(
                                    segment,
                                    intent,
                                    toolCatalog,
                                    segment.resolvedProfile.effectiveApprovalPolicy())) {
                        ToolIntent unknown = persistAndEmitOutcomeUnknown(
                                segment, intent, safeError(cause.getMessage()), now);
                        hasUnknownIntent = true;
                        unknownIntents.add(unknown);
                    }
                }
            }
            if (!hasUnknownIntent) {
                // Persist consumed toolCalls accounting (e.g., replay-safe tool executed before
                // outcome write failed) so recovery does not reconstruct a stale zero-call budget.
                RunAccounting currentAccounting =
                        segment.budgetTracker.snapshot(segment.currentActiveDuration());
                if (currentAccounting.toolCalls() > segment.checkpoint.accounting().toolCalls()) {
                    try {
                        RunCheckpoint accountingCheckpoint = withAccounting(
                                segment.checkpoint, currentAccounting, segment.run.revision() + 1L);
                        segment.commit(new RunCommit.AdvancePhase(
                                segment.runKey,
                                segment.run.revision(),
                                segment.session.tipEntryId(),
                                segment.lease.currentFence(),
                                segment.checkpoint.phase(),
                                segment.run.state(),
                                accountingCheckpoint,
                                List.of()));
                    } catch (RuntimeException accountingError) {
                        LOGGER.warn(
                                "Failed to persist consumed toolCalls accounting for run {} before "
                                        + "recovery-only exit: {}",
                                segment.runKey.runId(),
                                safeError(accountingError.getMessage()));
                    }
                }
                LOGGER.warn(
                        "Skipping OUTCOME_UNKNOWN park for run {} because batch '{}' has no OUTCOME_UNKNOWN intent; "
                                + "leaving checkpoint intact for recovery: {}",
                        segment.runKey.runId(),
                        batchId,
                        safeError(cause.getMessage()));
                segment.finished = true;
                return;
            }
            RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
            commitAndEmitRunOutcomeUnknown(
                    segment, segment.checkpoint.phase(), batchId, unknownIntents, accounting);
        } catch (RuntimeException parkError) {
            LOGGER.warn(
                    "Failed to park run {} as OUTCOME_UNKNOWN; leaving checkpoint intact for recovery: {}",
                    segment.runKey.runId(),
                    safeError(parkError.getMessage()));
            segment.finished = true;
        }
    }

    /**
     * Returns whether the active checkpoint batch still contains any {@code OUTCOME_UNKNOWN} or
     * non-safe {@code RUNNING} intent that forbids normal terminal closure.
     */
    private boolean hasUnresolvedNonSafeRunningOrUnknownIntent(SegmentState segment) {
        String batchId = segment.checkpoint.batchId();
        if (batchId == null) {
            return false;
        }
        List<ToolIntent> intents;
        try {
            intents = deps.runExecutionStore().findIntents(segment.runKey, batchId);
        } catch (RuntimeException lookupError) {
            LOGGER.warn(
                    "Failed to inspect active batch '{}' intents for run {}; preserving checkpoint: {}",
                    batchId,
                    segment.runKey.runId(),
                    safeError(lookupError.getMessage()));
            return true;
        }
        ToolCatalog toolCatalog = null;
        for (ToolIntent intent : intents) {
            if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                return true;
            }
            if (intent.state() == ToolIntentState.RUNNING) {
                if (toolCatalog == null) {
                    try {
                        toolCatalog = ensureTurnCatalog(segment).toolCatalog();
                    } catch (RuntimeException catalogError) {
                        LOGGER.warn(
                                "Failed to inspect tool catalog for run {}; preserving checkpoint: {}",
                                segment.runKey.runId(),
                                safeError(catalogError.getMessage()));
                        return true;
                    }
                }
                if (!isSafeToCloseInFlightIntent(
                        segment, intent, toolCatalog, segment.resolvedProfile.effectiveApprovalPolicy())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks whether an in-flight {@code RUNNING} intent may be closed without manual
     * reconciliation. Requires both the frozen intent policy and the registered live tool policy
     * to be {@link ReplayPolicy#SAFE} with an unchanged tool fingerprint.
     */
    private boolean isSafeToCloseInFlightIntent(
            SegmentState segment,
            ToolIntent intent,
            ToolCatalog toolCatalog,
            ApprovalPolicy effectiveApprovalPolicy) {
        if (intent.state() != ToolIntentState.RUNNING || intent.replayPolicy() != ReplayPolicy.SAFE) {
            return false;
        }
        AgentTool tool = toolCatalog.find(intent.toolName()).orElse(null);
        if (tool == null) {
            return false;
        }
        try {
            // Revocation during cancellation is also a fail-closed boundary; a formerly SAFE
            // tool must not be closed as though its side-effect outcome were still known.
            verifyToolAuthorization(segment, tool);
        } catch (JaException revoked) {
            return false;
        }
        String currentFingerprint =
                ToolBatchPreflight.computeToolFingerprint(tool, effectiveApprovalPolicy);
        return Objects.equals(intent.origin(), tool.origin())
                && intent.canSafeReplay(tool.flags().replayPolicy(), currentFingerprint, true);
    }

    /** Resolves the current turn's assistant message from memory or durable active path. */
    private AssistantMessage resolveCurrentAssistantMessage(SegmentState segment) {
        if (segment.lastAssistantMessage != null) {
            return segment.lastAssistantMessage;
        }
        String assistantEntryId = segment.checkpoint.assistantEntryId();
        if (assistantEntryId == null) {
            return null;
        }
        SessionReadView view = deps.sessionStore().readActive(segment.runKey.sessionKey());
        for (SessionEntry entry : view.activeEntries()) {
            if (entry.id().equals(assistantEntryId) && entry.type() == EntryType.MESSAGE) {
                Message decoded = MessageCodec.fromJson(entry.payload());
                if (decoded instanceof AssistantMessage assistant) {
                    segment.lastAssistantMessage = assistant;
                    return assistant;
                }
            }
        }
        return null;
    }

    /** Rebuilds last assistant message, tool results, and {@code returnDirect} flag on recovery. */
    private void rehydrateTurnArtifactsIfMissing(SegmentState segment) {
        if (!segment.returnDirectRequested && segment.checkpoint.turn().returnDirectRequested()) {
            segment.returnDirectRequested = true;
        }
        if (segment.lastAssistantMessage != null) {
            return;
        }
        String assistantEntryId = segment.checkpoint.assistantEntryId();
        if (assistantEntryId == null) {
            return;
        }
        SessionReadView view = deps.sessionStore().readActive(segment.runKey.sessionKey());
        List<SessionEntry> entries = view.activeEntries();
        boolean afterAssistant = false;
        List<ToolResultMessage> recoveredResults = new ArrayList<>();
        for (SessionEntry entry : entries) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            if (entry.id().equals(assistantEntryId)) {
                Message decoded = MessageCodec.fromJson(entry.payload());
                if (decoded instanceof AssistantMessage assistant) {
                    segment.lastAssistantMessage = assistant;
                    afterAssistant = true;
                }
                continue;
            }
            if (afterAssistant) {
                Message decoded = MessageCodec.fromJson(entry.payload());
                if (decoded instanceof ToolResultMessage toolResult) {
                    recoveredResults.add(toolResult);
                } else {
                    break;
                }
            }
        }
        if (segment.lastToolResults == null || segment.lastToolResults.isEmpty()) {
            segment.lastToolResults = List.copyOf(recoveredResults);
        }
    }

    /** Builds linearly chained append-only message entries starting at the committed session tip. */
    private List<SessionEntry> buildMessageEntries(SegmentState segment, List<? extends Message> messages) {
        if (messages.isEmpty()) {
            return List.of();
        }
        List<SessionEntry> entries = new ArrayList<>(messages.size());
        String parentId = segment.session.tipEntryId();
        long revision = segment.session.version();
        Instant now = deps.clock().instant();
        for (Message message : messages) {
            revision++;
            String entryId = "ent-" + UUID.randomUUID();
            entries.add(SessionEntry.message(
                    entryId, segment.session.sessionId(), parentId, revision, message, now));
            parentId = entryId;
        }
        return entries;
    }

    /** Returns true when every tool call targets the reserved structured-output submission tool. */
    private static boolean allSyntheticStructuredOutputCalls(AssistantMessage assistant) {
        List<ToolCall> calls = assistant.toolCalls();
        if (calls.isEmpty()) {
            return false;
        }
        for (ToolCall call : calls) {
            if (!ToolFallbackStrategy.isSyntheticTool(call.name())) {
                return false;
            }
        }
        return true;
    }

    /** Reuses the persisted effective mode; legacy checkpoints still select from runtime inputs. */
    private OutputStrategyMode selectEffectiveOutputStrategy(
            SegmentState segment, ModelRef model, OutputContract<?> contract) {
        OutputStrategyMode checkpointed = segment.checkpoint.output().effectiveStrategy();
        if (checkpointed != null) {
            return checkpointed;
        }
        if (segment.nativeFallbackUsed) {
            return OutputStrategyMode.TOOL_FALLBACK;
        }
        ModelProvider provider = deps.providerRegistry().resolve(model);
        ModelCapabilities caps = provider.capabilities(model).intersect(model.capabilities());
        return deps.structuredOutputCoordinator()
                .selectStrategy(contract, caps, hasVisibleBusinessTools(segment))
                .mode();
    }

    /** Checks whether synthetic structured-output tool handling is active for this response. */
    private boolean isToolFallbackStrategyActive(
            SegmentState segment, ModelRef model, OutputContract<?> contract) {
        return selectEffectiveOutputStrategy(segment, model, contract) == OutputStrategyMode.TOOL_FALLBACK;
    }

    /**
     * Checks whether any business tool is visible to the model for this turn.
     *
     * <p>Uses the planned request or frozen checkpoint tool set before consulting the live catalog,
     * so recovery preserves the visibility decision made when the request was dispatched.
     */
    private boolean hasVisibleBusinessTools(SegmentState segment) {
        if (segment.currentPlannedRequest != null) {
            return !segment.currentPlannedRequest.executableTools().isEmpty();
        }
        Set<String> checkpointTools = segment.checkpoint.turn().executableTools();
        if (checkpointTools != null) {
            return !checkpointTools.isEmpty();
        }
        RunProfileSnapshot profile = segment.checkpoint.profile();
        for (AgentTool tool : ensureTurnCatalog(segment).toolCatalog().tools()) {
            if (profile.permits(tool)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Builds the durable batch-level milestone draft once all tool outcomes have settled.
     *
     * <p>Individual {@code tool.execution_end} and {@code tool.outcome_unknown} events are now
     * appended atomically inside each intent's {@link RunCommit.CommitToolIntentResult} so late
     * replay consumers never see duplicates or unprojected receipts.
     */
    private static List<JournalEventDraft> buildToolBatchMilestones(
            SegmentState segment,
            String batchId,
            List<ToolIntent> intents,
            List<SessionEntry> resultEntries) {
        return List.of(milestoneDraft(
                "tool.batch_committed",
                segment.checkpoint.assistantEntryId(),
                JsonObject.builder()
                        .put("batchId", batchId)
                        .put("count", resultEntries.size())
                        .build()));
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

    /** Extracts the committed journal cursor for {@code tool.execution_end} matching {@code toolCallId}. */
    private static Long cursorForToolExecutionEnd(CommitResult committed, String toolCallId) {
        if (committed == null || committed.appendedEvents().isEmpty()) {
            return null;
        }
        for (JournalEvent event : committed.appendedEvents()) {
            if ("tool.execution_end".equals(event.eventType())
                    && Objects.equals(toolCallId, event.payload().getString("toolCallId"))) {
                return event.cursor();
            }
        }
        return null;
    }

    /**
     * Atomically advances the run to {@link RunState#OUTCOME_UNKNOWN} together with the canonical
     * {@code run.outcome_unknown} milestone draft, then emits {@link AgentEvent.RunOutcomeUnknown}
     * strictly after commit confirmation with the exact committed journal cursor.
     */
    private void commitAndEmitRunOutcomeUnknown(
            SegmentState segment,
            ExecutionPhase phase,
            String batchId,
            List<ToolIntent> batchIntents,
            RunAccounting accounting) {
        List<ToolIntent> unknownIntents = batchIntents.stream()
                .filter(intent -> intent.state() == ToolIntentState.OUTCOME_UNKNOWN)
                .toList();
        List<String> unknownToolCallIds = unknownIntents.stream()
                .map(ToolIntent::toolCallId)
                .toList();
        String safeBatchId = (batchId == null || batchId.isBlank()) ? "unknown" : batchId;
        RunCheckpoint blockedCheckpoint =
                withAccounting(segment.checkpoint, accounting, segment.run.revision() + 1L);
        JournalEventDraft runUnknownDraft =
                RunTransitionRules.runOutcomeUnknownDraft(safeBatchId, unknownIntents);
        CommitResult committed = segment.commit(new RunCommit.AdvancePhase(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                phase,
                RunState.OUTCOME_UNKNOWN,
                blockedCheckpoint,
                List.of(runUnknownDraft)));
        segment.handle.transitionState(RunState.OUTCOME_UNKNOWN);
        segment.handle.emit(
                new AgentEvent.RunOutcomeUnknown(segment.runKey, safeBatchId, unknownToolCallIds),
                cursorForEvent(committed, RunTransitionRules.EVENT_RUN_OUTCOME_UNKNOWN));
        segment.finished = true;
    }

    /** Builds canonical {@code tool.execution_end} drafts for batch-committed intent closures. */
    private static List<JournalEventDraft> buildToolCloseDrafts(List<PendingToolClose> newlyClosed) {
        if (newlyClosed.isEmpty()) {
            return List.of();
        }
        List<JournalEventDraft> drafts = new ArrayList<>(newlyClosed.size());
        for (PendingToolClose pending : newlyClosed) {
            ToolIntent updated = pending.updated();
            drafts.add(milestoneDraft(
                    "tool.execution_end",
                    null,
                    AgentEventWireCodec.encodeToolExecutionEndPayload(
                            updated.toolCallId(),
                            updated.toolName(),
                            updated.executionKey(),
                            pending.result())));
        }
        return drafts;
    }

    /** Emits live {@code tool.execution_end} events strictly after their batch commit succeeds. */
    private static void emitToolClosesAfterCommit(
            SegmentState segment,
            CommitResult committed,
            List<PendingToolClose> newlyClosed) {
        for (PendingToolClose pending : newlyClosed) {
            ToolIntent updated = pending.updated();
            segment.handle.emit(
                    new AgentEvent.ToolExecutionEnd(
                            segment.runKey,
                            updated.toolCallId(),
                            updated.toolName(),
                            updated.executionKey(),
                            pending.result()),
                    cursorForToolExecutionEnd(committed, updated.toolCallId()));
        }
    }

    /** Builds canonical {@code tool.execution_end} drafts for unexecuted tool-call closures. */
    private static List<JournalEventDraft> buildUnexecutedToolCloseDrafts(List<ToolIntent> intents) {
        if (intents.isEmpty()) {
            return List.of();
        }
        List<JournalEventDraft> drafts = new ArrayList<>(intents.size());
        for (ToolIntent intent : intents) {
            ToolResult result = intent.effectiveProjectedResult();
            if (result == null) {
                continue;
            }
            drafts.add(milestoneDraft(
                    "tool.execution_end",
                    null,
                    AgentEventWireCodec.encodeToolExecutionEndPayload(
                            intent.toolCallId(),
                            intent.toolName(),
                            intent.executionKey(),
                            result)));
        }
        return drafts;
    }

    /**
     * Emits live {@code tool.execution_end} events for unexecuted tool calls strictly after their
     * enclosing commit succeeds, paired with each event's committed journal cursor.
     */
    private static void emitUnexecutedToolClosesAfterCommit(
            SegmentState segment, CommitResult committed, List<ToolIntent> intents) {
        for (ToolIntent intent : intents) {
            ToolResult result = intent.effectiveProjectedResult();
            if (result == null) {
                continue;
            }
            segment.handle.emit(
                    new AgentEvent.ToolExecutionEnd(
                            segment.runKey,
                            intent.toolCallId(),
                            intent.toolName(),
                            intent.executionKey(),
                            result),
                    cursorForToolExecutionEnd(committed, intent.toolCallId()));
        }
    }

    /** Formats a {@link ChildWaitResult} using the shared bounded JSON encoder. */
    private static JsonObject formatChildWaitResult(ChildWaitResult childWait) {
        return SubRunToolSupport.encodeChildWaitResult(childWait);
    }

    /** Pairs a committed model-response result with unexecuted tool intents awaiting live close. */
    private record ModelResponseCommit(
            CommitResult committed, List<ToolIntent> unexecutedClosedIntents) {
    }

    /** Pairs pre-transition and closed intent snapshots for post-commit milestone emission. */
    private record PendingToolClose(ToolIntent original, ToolIntent updated, ToolResult result) {
    }

    /**
     * Resolves the terminal {@link RunState} from segment failure/cancellation flags, falling back
     * to persisted run state and {@code errorCode} on recovery so crashed failures or cancellations
     * are never misreported as {@code COMPLETED}.
     */
    private static RunState resolveTerminalState(SegmentState segment) {
        if (segment.terminalState != null) {
            return segment.terminalState;
        }
        if (segment.run.isCancelRequested()
                || segment.lease.isCancelRequested()
                || (segment.isCancelled() && !segment.isRuntimeShutdown())) {
            return RunState.CANCELLED;
        }
        if (segment.terminalFailure != null || segment.run.errorCode() != null) {
            return RunState.FAILED;
        }
        return RunState.COMPLETED;
    }

    /**
     * Captures the exact set of intents eligible to invoke tool code in {@link ToolBatchExecutor},
     * paired with their pre-execution attempt counts, so budget reservation and settlement always
     * account for the exact same calls and never charge already-resolved suspension intents.
     */
    private Map<Integer, Integer> collectExecutableAttempts(
            List<ToolIntent> intents,
            ToolCatalog toolCatalog,
            ToolExecutionPolicy policy,
            boolean authorized,
            ApprovalPolicy effectiveApprovalPolicy) {
        Map<Integer, Integer> executable = new LinkedHashMap<>();
        for (ToolIntent intent : intents) {
            ToolIntentState state = intent.state();
            if (state.isTerminal() || state == ToolIntentState.OUTCOME_UNKNOWN) {
                continue;
            }
            AgentTool tool = toolCatalog.find(intent.toolName()).orElse(null);
            if (tool == null) {
                continue;
            }
            String currentFingerprint =
                    ToolBatchPreflight.computeToolFingerprint(tool, effectiveApprovalPolicy);
            if (!Objects.equals(intent.origin(), tool.origin())) {
                continue;
            }
            if (state == ToolIntentState.RUNNING) {
                if (intent.attempt() <= policy.maxReplayAttempts()
                        && intent.canSafeReplay(tool.flags().replayPolicy(), currentFingerprint, authorized)) {
                    executable.put(intent.callIndex(), intent.attempt());
                }
            } else if (Objects.equals(intent.toolFingerprint(), currentFingerprint)) {
                executable.put(intent.callIndex(), intent.attempt());
            }
        }
        return executable;
    }

    /**
     * Closes non-terminal intents cleanly when pre-execution tool budget reservation fails so no
     * dangling {@code PREPARED} intents or unbalanced tool calls remain in history. Returns
     * {@code true} if an unsafe in-flight {@code RUNNING} intent forced parking in
     * {@code OUTCOME_UNKNOWN}.
     */
    private boolean closeIntentsOnBudgetExceeded(
            SegmentState segment, List<ToolIntent> intents, String reason) {
        Instant now = deps.clock().instant();
        ToolCatalog toolCatalog = ensureTurnCatalog(segment).toolCatalog();
        String batchId = segment.checkpoint.batchId() != null && !segment.checkpoint.batchId().isBlank()
                ? segment.checkpoint.batchId()
                : (intents.isEmpty() ? "unknown" : intents.getFirst().batchId());
        String safeMessage = safeError(defaultReason(reason, "Tool call budget exceeded"));
        List<ToolIntent> closedIntents = new ArrayList<>(intents.size());
        List<PendingToolClose> newlyClosed = new ArrayList<>();
        List<Message> closedMessages = new ArrayList<>(intents.size());
        boolean hasOutcomeUnknown = false;
        for (ToolIntent intent : intents) {
            if (intent.state().isTerminal()) {
                ToolResult existing = intent.effectiveProjectedResult() != null
                        ? intent.effectiveProjectedResult()
                        : ToolResult.error("Tool closed before budget check");
                closedIntents.add(intent);
                closedMessages.add(new ToolResultMessage(
                        intent.toolCallId(),
                        intent.toolName(),
                        existing.content(),
                        existing.isError(),
                        now,
                        existing.duration()));
                continue;
            }
            if (intent.state() == ToolIntentState.OUTCOME_UNKNOWN) {
                hasOutcomeUnknown = true;
                closedIntents.add(intent);
                continue;
            }
            if (intent.state() == ToolIntentState.RUNNING) {
                if (!isSafeToCloseInFlightIntent(
                        segment, intent, toolCatalog, segment.resolvedProfile.effectiveApprovalPolicy())) {
                    hasOutcomeUnknown = true;
                    String unknownReason = "Tool budget exceeded while unsafe in-flight tool '"
                            + intent.toolName() + "' was running; outcome may be unknown";
                    ToolIntent unknown = persistAndEmitOutcomeUnknown(
                            segment, intent, safeError(unknownReason), now);
                    closedIntents.add(unknown);
                    continue;
                }
            }
            ToolResult rejectedResult = ToolResult.error(safeMessage);
            ToolIntentState targetState = intent.state() == ToolIntentState.RUNNING
                    ? ToolIntentState.FAILED
                    : ToolIntentState.REJECTED;
            ToolIntent updated = copyIntent(intent, targetState, intent.attempt(), rejectedResult, now);
            closedIntents.add(updated);
            newlyClosed.add(new PendingToolClose(intent, updated, rejectedResult));
            closedMessages.add(new ToolResultMessage(
                    updated.toolCallId(),
                    updated.toolName(),
                    rejectedResult.content(),
                    true,
                    now,
                    Duration.ZERO));
        }
        if (hasOutcomeUnknown) {
            for (PendingToolClose pending : newlyClosed) {
                persistAndEmitToolClosed(
                        segment, pending.original(), pending.updated().state(), pending.result(), now);
            }
            RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
            commitAndEmitRunOutcomeUnknown(
                    segment, ExecutionPhase.EXECUTE_TOOLS, batchId, closedIntents, accounting);
            return true;
        }
        List<SessionEntry> entries = buildMessageEntries(segment, closedMessages);
        RunAccounting accounting = segment.budgetTracker.snapshot(segment.currentActiveDuration());
        RunCheckpoint nextCheckpoint = new RunCheckpoint(
                segment.runKey,
                segment.run.revision() + 1L,
                ExecutionPhase.FINALIZE_RUN,
                segment.checkpoint.turnIndex(),
                lastTip(entries, segment.session.tipEntryId()),
                segment.checkpoint.assistantEntryId(),
                null,
                segment.checkpoint.profile(),
                segment.checkpoint.turn(),
                accounting,
                segment.checkpoint.output(),
                segment.checkpoint.queues());
        List<JournalEventDraft> endDrafts = buildToolCloseDrafts(newlyClosed);
        CommitResult committed = segment.commit(new RunCommit.CommitToolBatch(
                segment.runKey,
                segment.run.revision(),
                segment.session.tipEntryId(),
                segment.lease.currentFence(),
                EntryBatch.of(entries),
                closedIntents,
                null,
                ExecutionPhase.FINALIZE_RUN,
                nextCheckpoint,
                accounting,
                endDrafts,
                segment.run.state(),
                JaErrorCode.BUDGET_EXCEEDED.code(),
                safeMessage));
        emitToolClosesAfterCommit(segment, committed, newlyClosed);
        return false;
    }

    /**
     * Settles dispatched tool calls against the run budget and releases any unused reservation so
     * both normal completion and {@code OUTCOME_UNKNOWN} parking share one accounting path.
     */
    private static RunAccounting settleToolCalls(
            SegmentState segment,
            BudgetReservation toolReservation,
            List<ToolIntent> intents,
            Map<Integer, Integer> executableAttempts) {
        int executedCount = countExecutedCalls(intents, executableAttempts);
        if (toolReservation != null) {
            return segment.budgetTracker.settle(toolReservation, null, Usage.ZERO, 0, executedCount);
        }
        if (executedCount > 0) {
            return segment.budgetTracker.settle(null, null, Usage.ZERO, 0, executedCount);
        }
        return segment.budgetTracker.snapshot(segment.currentActiveDuration());
    }

    /** Counts reserved intents that actually incremented their attempt count during execution. */
    private static int countExecutedCalls(
            List<ToolIntent> intents, Map<Integer, Integer> reservedAttempts) {
        int count = 0;
        for (ToolIntent intent : intents) {
            Integer priorAttempt = reservedAttempts.get(intent.callIndex());
            if (priorAttempt != null && intent.attempt() > priorAttempt) {
                count++;
            }
        }
        return count;
    }

    /** Copies a {@link ToolIntent} into an updated state while preserving its execution key. */
    private static ToolIntent copyIntent(
            ToolIntent source,
            ToolIntentState state,
            int attempt,
            ToolResult result,
            Instant updatedAt) {
        return copyIntent(source, state, attempt, result, source.projectedResult(), updatedAt);
    }

    /** Copies a {@link ToolIntent} updating both durable receipt and bounded projected result. */
    private static ToolIntent copyIntent(
            ToolIntent source,
            ToolIntentState state,
            int attempt,
            ToolResult result,
            ToolResult projectedResult,
            Instant updatedAt) {
        return new ToolIntent(
                source.run(),
                source.batchId(),
                source.callIndex(),
                source.toolCallId(),
                source.toolName(),
                source.arguments(),
                source.toolFingerprint(),
                source.replayPolicy(),
                source.executionKey(),
                state,
                attempt,
                source.generation(),
                result,
                source.resolutionActor(),
                source.resolutionReason(),
                updatedAt,
                source.origin(),
                projectedResult);
    }

    /** Returns a copy of {@code checkpoint} reflecting the supplied accounting snapshot and revision. */
    private static RunCheckpoint withAccounting(
            RunCheckpoint checkpoint, RunAccounting accounting, long nextRevision) {
        return new RunCheckpoint(
                checkpoint.key(),
                nextRevision,
                checkpoint.phase(),
                checkpoint.turnIndex(),
                checkpoint.expectedTipEntryId(),
                checkpoint.assistantEntryId(),
                checkpoint.batchId(),
                checkpoint.profile(),
                checkpoint.turn(),
                accounting,
                checkpoint.output(),
                checkpoint.queues());
    }

    /** Builds a {@link JournalEventDraft} carrying redacted milestone metadata. */
    private static JournalEventDraft milestoneDraft(
            String eventType, String entryId, JsonObject payload) {
        return new JournalEventDraft(eventType, entryId, payload);
    }

    /** Returns the final entry id of a non-empty batch or the prior tip otherwise. */
    private static String lastTip(List<SessionEntry> entries, String fallbackTip) {
        return entries.isEmpty() ? fallbackTip : entries.getLast().id();
    }

    /** Detects upstream context-window overflow across structured codes and classifier heuristics. */
    private static boolean isContextOverflow(JaException error) {
        if (error.errorCode() == JaErrorCode.CONTEXT_LENGTH_EXCEEDED) {
            return true;
        }
        return ContextOverflowClassifier.classify(
                        error.httpStatus(), error.code(), null, error.getMessage(), error)
                .filter(classified -> classified.errorCode() == JaErrorCode.CONTEXT_LENGTH_EXCEEDED)
                .isPresent();
    }

    /** Links a parent run cancellation token to the segment-local token source. */
    private static AutoCloseable linkCancellation(
            CancellationToken parent, CancellationTokenSource child) {
        if (parent == null) {
            return () -> {
                // No parent cancellation token to unlink.
            };
        }
        return parent.onCancel(() -> child.cancel(defaultReason(parent.reason(), "Operation aborted")));
    }

    /** Normalizes arbitrary throwables into a typed {@link JaException}. */
    private static JaException toJaException(Throwable rawError, boolean cancelled) {
        Throwable error = rawError;
        while ((error instanceof CompletionException || error instanceof ExecutionException)
                && error.getCause() != null) {
            error = error.getCause();
        }
        if (error instanceof JaException jaError) {
            return jaError;
        }
        if (cancelled || error instanceof CancellationException) {
            return JaException.cancelled(defaultReason(error.getMessage(), "Operation aborted"), error);
        }
        if (error instanceof InterruptedException) {
            Thread.currentThread().interrupt();
            return JaException.cancelled("Interrupted during run execution", error);
        }
        return JaException.internalError(safeError(error.getMessage()), error);
    }

    /** Measures elapsed duration on the monotonic clock. */
    private static Duration elapsedSince(long startNanos) {
        return Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
    }

    /** Redacts and bounds diagnostic strings before logging or persisting. */
    private static String safeError(String message) {
        String raw = message == null || message.isBlank() ? "Unexpected error" : message;
        return SensitiveDataSanitizer.sanitizeDiagnostic(raw, MAX_DIAGNOSTIC_CHARS);
    }

    /** Returns {@code value} when non-blank, otherwise {@code fallback}. */
    private static String defaultReason(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    /** Closes optional handles without masking the active execution result. */
    private static void closeQuietly(AutoCloseable closeable, String label) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception error) {
            LOGGER.warn("Failed to close {}: {}", label, safeError(error.getMessage()));
        }
    }

    /** Outcome of evaluating a turn's structured-output contract. */
    private record OutputCheckOutcome(
            UserMessage correctionMessage,
            OutputProgress updatedProgress,
            AgentEvent.OutputCorrectionRequested correctionEvent,
            JournalEventDraft correctionDraft) {
    }

    /**
     * Mutable execution state strictly confined to one {@link #advance(ExecutionSegment)}
     * segment. Commit cursor updates serialize on {@link #commitLock} so concurrent tool-intent
     * lifecycle callbacks never race on {@code expectedRevision}.
     *
     * @author kongweiguang
     */
    private final class SegmentState {
        private final Object commitLock = new Object();
        private final RunHandle handle;
        private final RunKey runKey;
        private final SegmentLease lease;
        private final ExecutionSegment executionSegment;
        private final CancellationTokenSource cancelToken;
        private final BudgetTracker budgetTracker;
        private final LoopGuardEngine loopGuard;
        private final long segmentStartNanos;
        private final Duration priorActiveDuration;
        private volatile ResolvedRunProfile resolvedProfile;

        private volatile SessionSnapshot session;
        private volatile StoredRun run;
        private volatile RunCheckpoint checkpoint;
        private volatile boolean finished;

        private List<ContextContribution> cachedContributions;
        private PlannedRequest currentPlannedRequest;
        private TurnCatalogSnapshot turnCatalogSnapshot;
        private List<UserMessage> pendingTurnMessages = List.of();
        private boolean consumingFollowUp;
        private boolean thresholdCompactionAttempted;
        private boolean turnStartedEmitted;
        private AssistantMessage lastAssistantMessage;
        private List<ToolResultMessage> lastToolResults = List.of();
        private Usage lastTurnUsage = Usage.ZERO;
        private boolean returnDirectRequested;
        private boolean nativeFallbackUsed;
        private OutputStrategyMode plannedOutputStrategy;
        private OutputStrategyMode selectedOutputStrategy;
        private List<OutputViolation> pendingOutputViolations = List.of();
        private Object validatedStructuredValue;
        private JsonObject validatedStructuredJson;
        private RunState terminalState;
        private JaException terminalFailure;
        private String terminationReason;

        private SegmentState(
                RunHandle handle,
                RunKey runKey,
                SessionSnapshot session,
                StoredRun run,
                RunCheckpoint checkpoint,
                SegmentLease lease,
                CancellationTokenSource cancelToken,
                BudgetTracker budgetTracker,
                LoopGuardEngine loopGuard,
                long segmentStartNanos,
                Duration priorActiveDuration,
                ResolvedRunProfile resolvedProfile,
                ExecutionSegment executionSegment) {
            this.handle = handle;
            this.runKey = runKey;
            this.session = session;
            this.run = run;
            this.checkpoint = checkpoint;
            this.lease = lease;
            this.executionSegment = executionSegment;
            this.cancelToken = cancelToken;
            this.budgetTracker = budgetTracker;
            this.loopGuard = loopGuard;
            this.segmentStartNanos = segmentStartNanos;
            this.priorActiveDuration = priorActiveDuration;
            this.resolvedProfile = Objects.requireNonNull(resolvedProfile, "resolvedProfile");
        }

        private Duration currentActiveDuration() {
            return priorActiveDuration.plus(elapsedSince(segmentStartNanos));
        }

        private RunAccounting currentAccounting() {
            return budgetTracker.snapshot(currentActiveDuration());
        }

        private boolean isDurableUserCancelled() {
            return run.isCancelRequested()
                    || lease.isCancelRequested()
                    || handle.stopCause() == StopCause.USER_CANCEL;
        }

        private boolean isRuntimeShutdown() {
            return !isDurableUserCancelled() && handle.stopCause() == StopCause.RUNTIME_SHUTDOWN;
        }

        private boolean isCancelled() {
            return cancelToken.isCancelled()
                    || handle.cancellation().isCancelled()
                    || run.isCancelRequested()
                    || lease.isCancelRequested();
        }

        private void markCancelled(String reason) {
            terminalState = RunState.CANCELLED;
            terminationReason = defaultReason(reason, "Operation aborted");
            terminalFailure = JaException.cancelled(terminationReason);
        }

        private void markFailed(JaException failure) {
            terminalState = RunState.FAILED;
            terminalFailure = failure;
            terminationReason = safeError(failure.getMessage());
        }

        private CommitResult commit(RunCommit commit) {
            CommitResult result;
            synchronized (commitLock) {
                result = deps.runExecutionStore().commit(commit);
                session = result.session();
                run = result.run();
                if (result.checkpoint() != null) {
                    checkpoint = result.checkpoint();
                }
                if (executionSegment != null) {
                    executionSegment.markDurableProgressCommitted();
                }
            }
            if (!result.appendedEvents().isEmpty()) {
                handle.onCommittedEvents(result.appendedEvents());
            }
            return result;
        }
    }
}
