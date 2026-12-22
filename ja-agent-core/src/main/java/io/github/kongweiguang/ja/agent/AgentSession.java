/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent;

import io.github.kongweiguang.ja.agent.context.ContextManager;
import io.github.kongweiguang.ja.agent.execution.internal.RunEngine;
import io.github.kongweiguang.ja.agent.internal.SessionLifecycle;
import io.github.kongweiguang.ja.agent.subrun.SubRunExecutor;

import io.github.kongweiguang.ja.agent.execution.internal.RecoveryValidator;
import io.github.kongweiguang.ja.agent.suspension.SuspensionService;
import io.github.kongweiguang.ja.agent.context.CompactionOutcome;
import io.github.kongweiguang.ja.agent.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.context.CompactionStatus;
import io.github.kongweiguang.ja.agent.context.CompactionStrategy;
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
import io.github.kongweiguang.ja.agent.store.JournalEventDraft;
import io.github.kongweiguang.ja.agent.delivery.LiveEventChannel;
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
import io.github.kongweiguang.ja.agent.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.tool.ToolResult;
import io.github.kongweiguang.ja.ai.media.AttachmentPolicy;
import io.github.kongweiguang.ja.ai.media.ValidatedAttachment;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.json.JsonObject;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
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
    private static final String PROFILE_VERSION = "1.0";
    private static final String COMPACT_OPERATION_PREFIX = "ja-compact:";

    private final SessionKey key;
    private final SessionDependencies deps;
    private final SessionLifecycle lifecycle;
    private final ContextManager contextManager;
    private final SteeringQueue steeringQueue = new SteeringQueue();
    private final FollowUpQueue followUpQueue = new FollowUpQueue();

    private final Object stateLock = new Object();
    /** Access-ordered LRU cache holding only terminal run handles. */
    private final LinkedHashMap<String, DefaultAgentRun<?>> terminalCache =
            new LinkedHashMap<>(MAX_CACHED_TERMINAL_RUNS + 1, 0.75f, true);
    /** Live handles for runs waiting on a durable suspension batch, pinned outside terminal LRU. */
    private final Map<String, DefaultAgentRun<?>> suspendedRunsById = new LinkedHashMap<>();
    private DefaultAgentRun<?> activeRun;
    private SessionLifecycle.SessionPermit activePermit;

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
            SuspensionService suspensionService,
            RecoveryValidator recoveryValidator,
            SubRunExecutor subRunExecutor,
            RunEngine runEngine,
            CompactionStrategy compactionStrategy,
            ContextPolicy contextPolicy,
            TokenEstimator tokenEstimator,
            ProviderRegistry providerRegistry,
            AttachmentPolicy attachmentPolicy,
            Function<String, Optional<RunProfile>> profileResolver,
            RunProfile defaultProfile,
            Function<String, Optional<OutputContract<?>>> contractResolver,
            Supplier<ToolCatalog> toolCatalogSupplier,
            String systemPrompt,
            List<PromptSection> basePromptSections,
            Function<List<PromptSection>, List<PromptSection>> promptSectionsResolver,
            Function<RunProfile, RunEngine.TurnCatalogSnapshot> turnCatalogSnapshotSupplier,
            Integer maxTokens,
            List<AgentMiddleware> middlewares,
            ExecutorService executor,
            Clock clock,
            String instanceId,
            Duration leaseDuration,
            Duration shutdownTimeout,
            Consumer<AgentSession> closeListener) {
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
            Objects.requireNonNull(compactionStrategy, "compactionStrategy");
            Objects.requireNonNull(contextPolicy, "contextPolicy");
            Objects.requireNonNull(tokenEstimator, "tokenEstimator");
            Objects.requireNonNull(providerRegistry, "providerRegistry");
            Objects.requireNonNull(attachmentPolicy, "attachmentPolicy");
            Objects.requireNonNull(profileResolver, "profileResolver");
            Objects.requireNonNull(defaultProfile, "defaultProfile");
            Objects.requireNonNull(contractResolver, "contractResolver");
            Objects.requireNonNull(toolCatalogSupplier, "toolCatalogSupplier");
            systemPrompt = systemPrompt == null ? "" : systemPrompt;
            basePromptSections = basePromptSections == null ? List.of() : List.copyOf(basePromptSections);
            Objects.requireNonNull(promptSectionsResolver, "promptSectionsResolver");
            Objects.requireNonNull(turnCatalogSnapshotSupplier, "turnCatalogSnapshotSupplier");
            middlewares = middlewares == null ? List.of() : List.copyOf(middlewares);
            Objects.requireNonNull(executor, "executor");
            Objects.requireNonNull(clock, "clock");
            if (instanceId == null || instanceId.isBlank()) {
                throw JaException.invalidArgument("instanceId cannot be blank");
            }
            Objects.requireNonNull(leaseDuration, "leaseDuration");
            Objects.requireNonNull(shutdownTimeout, "shutdownTimeout");
            Objects.requireNonNull(closeListener, "closeListener");
        }
    }

    /** Creates a session facade whose durable history remains owned by the configured store ports. */
    AgentSession(SessionKey key, SessionDependencies deps) {
        this.key = Objects.requireNonNull(key, "key");
        this.deps = Objects.requireNonNull(deps, "deps");
        this.lifecycle = new SessionLifecycle(key.sessionId(), deps.clock());
        this.contextManager = new ContextManager(deps.tokenEstimator());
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
     * pre-validating attachments once, and transferring the {@link SessionLifecycle.SessionPermit}
     * to the background execution task.
     */
    public <T> AgentRun<T> start(RunRequest<T> request) {
        Objects.requireNonNull(request, "request");
        String operationKey = OperationKeys.requireValidOperationKey(request.operationKey());
        RunProfile profile = resolveProfile(request.profileId());
        RunProfileSnapshot profileSnapshot = freezeEffectiveProfile(
                profile, request.options(), request.output());
        OutputContract<T> output = request.output();
        String contractId = output == null ? profileSnapshot.outputContractId() : output.id();
        String contractFingerprint = output == null ? null : output.fingerprint();
        String requestFingerprint = computeStartFingerprint(
                profileSnapshot, contractId, contractFingerprint, request.message());
        Optional<StoredOperation> existingOp = deps.runStore().findOperation(key, operationKey);
        if (existingOp.isPresent()) {
            StoredOperation bound = existingOp.get();
            if (!bound.requestFingerprint().equals(requestFingerprint)) {
                throw new SessionConflictException(
                        key.sessionId(),
                        "Operation key '" + operationKey
                                + "' was already bound with a different request fingerprint");
            }
            Optional<StoredRun> existingRun =
                    deps.runStore().findRun(RunKey.of(key, bound.runId()));
            if (existingRun.isPresent()) {
                return resolveReplayRun(existingRun.get(), output);
            }
        }

        Map<AttachmentContent, ValidatedAttachment> validatedBytes =
                validateAndDecodeAttachments(List.of(request.message()), profileSnapshot.defaultModel());

        SessionLifecycle.SessionPermit permit =
                lifecycle.acquire(SessionLifecycle.Operation.RUN);
        boolean transferred = false;
        DefaultAgentRun<T> createdRun = null;
        try {
            ensureNoOpenSuspension();
            Instant now = deps.clock().instant();
            SessionSnapshot snapshot = snapshot();
            EntryBatch initialBatch = encodeMessages(
                    List.of(request.message()),
                    snapshot.tipEntryId(),
                    snapshot.version(),
                    now,
                    validatedBytes);
            String firstEntryId = initialBatch.entries().getFirst().id();
            String runId = UUID.randomUUID().toString();
            RunKey runKey = RunKey.of(key, runId);
            ExecutionFence fence = new ExecutionFence(
                    deps.instanceId(), 0L, now.plus(deps.leaseDuration()));

            OutputProgress outputProgress = contractId == null
                    ? OutputProgress.none()
                    : new OutputProgress(contractId, contractFingerprint, 0);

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
            CommitResult committed = deps.runStore().start(command);
            if (committed.idempotentReplay()) {
                return resolveReplayRun(committed.run(), output);
            }

            RunOptions options = request.options();
            Integer effectiveMaxTokens = options != null && options.maxTokens() != null
                    ? options.maxTokens()
                    : deps.maxTokens();
            Double effectiveTemperature = options == null ? null : options.temperature();
            createdRun = createLiveRun(
                    committed.run().key(),
                    RunState.ACCEPTED,
                    permit.cancellation(),
                    output,
                    profile,
                    effectiveMaxTokens,
                    effectiveTemperature);
            createdRun.fence(committed.run().fence());
            createdRun.registerObservers();
            synchronized (stateLock) {
                activeRun = createdRun;
                activePermit = permit;
            }
            DefaultAgentRun<T> runToExecute = createdRun;
            ExecutionFence effectiveFence = committed.run().fence();
            deps.executor().execute(() -> {
                try (SessionLifecycle.SessionPermit held = permit) {
                    deps.runEngine().advance(runToExecute, effectiveFence);
                } catch (Throwable error) {
                    completeFailedUnexpectedly(runToExecute, error);
                } finally {
                    onSegmentExited(runToExecute);
                }
            });
            transferred = true;
            return createdRun;
        } catch (RuntimeException error) {
            if (createdRun != null) {
                completeFailedUnexpectedly(createdRun, error);
                onSegmentExited(createdRun);
            }
            throw error;
        } finally {
            if (!transferred) {
                permit.close();
            }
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
            DefaultAgentRun<?> restored = DefaultAgentRun.restoredTerminal(
                    stored, contract, null, deps.liveEventChannel(), deps.clock());
            return Optional.of(restored);
        }
        return Optional.of(DefaultAgentRun.restoredSnapshot(
                stored, contract, deps.liveEventChannel(), deps.clock(), this::abortHandle));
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
        RunState targetState = request.disposition() == OutcomeDisposition.TERMINATE_RUN
                ? RunState.FAILED
                : RunState.RUNNING;
        ExecutionPhase nextPhase = request.disposition() == OutcomeDisposition.TERMINATE_RUN
                ? ExecutionPhase.FINALIZE_RUN
                : ExecutionPhase.EXECUTE_TOOLS;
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
        List<JournalEventDraft> drafts = List.of(new JournalEventDraft(
                "tool.outcome_resolved",
                checkpoint.expectedTipEntryId(),
                JsonObject.builder()
                        .put("batchId", request.batchId())
                        .put("callIndex", request.callIndex())
                        .put("toolCallId", target.toolCallId())
                        .put("disposition", request.disposition().name())
                        .put("actor", request.actor())
                        .put("reason", SensitiveDataSanitizer.sanitizeDiagnostic(
                                request.reason(), MAX_DIAGNOSTIC_CHARS))
                        .build()));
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
        CommitResult result = deps.runStore().commit(commit);
        if (!result.idempotentReplay()) {
            if (result.run().state() == RunState.RUNNING) {
                dispatchResolvedRun(result.run());
            } else if (result.run().state().isTerminal()) {
                completeAndEvictParkedRun(result.run(), request.reason());
            }
        }
        return result;
    }

    /** Manually compacts an idle session, returning the committed boundary payload when applied. */
    public Optional<CompactionPayload> compact() {
        CompactionOutcome outcome = compact(CompactionRequest.manual());
        return outcome.isApplied() ? Optional.of(outcome.payload()) : Optional.empty();
    }

    /**
     * Manually compacts an idle session under a scoped {@link SessionLifecycle.SessionPermit}.
     *
     * <p>Holding the permit in a {@code try}-with-resources block spanning active-path reads,
     * summarization, and durable commit eliminates the P0-1 manual compaction lock leak even if any
     * step throws before summarization begins.
     */
    public CompactionOutcome compact(CompactionRequest request) {
        Objects.requireNonNull(request, "request");
        try (SessionLifecycle.SessionPermit permit =
                lifecycle.acquire(SessionLifecycle.Operation.COMPACT)) {
            ensureNoOpenSuspension();
            SessionReadView readView = deps.sessionStore().readActive(key);
            SessionTree tree = deps.sessionStore().readTree(key);
            SessionSnapshot expectedSnapshot = readView.session();
            RunProfile profile = deps.defaultProfile();
            String systemPrompt = effectiveSystemPrompt(profile);
            List<PromptSection> promptSections = resolvePromptSections(profile);
            List<ToolDefinition> tools = deps.toolCatalogSupplier().get().definitions().stream()
                    .filter(def -> profile.isToolAllowed(def.name()) && profile.isMcpToolAllowed(def.name()))
                    .toList();
            ContextUsage usage = contextManager.measure(
                    readView,
                    deps.contextPolicy(),
                    profile.defaultModel(),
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
            CompactionOutcome outcome = deps.compactionStrategy().compact(
                    tree,
                    deps.contextPolicy(),
                    request,
                    fixedRequestTokens,
                    usage.effectiveInputTokens(),
                    usage.source(),
                    permit.cancellation());
            if (!outcome.isApplied()) {
                return outcome;
            }
            permit.cancellation().throwIfCancelled();
            commitManualCompactionEntry(expectedSnapshot, outcome.payload(), request);
            contextManager.invalidateAnchor();
            return outcome;
        }
    }

    /** Switches this session's active tip to an existing entry without copying history. */
    public SessionSnapshot branch(String targetEntryId) {
        Objects.requireNonNull(targetEntryId, "targetEntryId");
        try (SessionLifecycle.SessionPermit ignored =
                lifecycle.acquire(SessionLifecycle.Operation.COMPACT)) {
            ensureNoOpenSuspension();
            SessionSnapshot current = snapshot();
            SessionSnapshot updated = deps.sessionStore().branch(key, current.version(), targetEntryId);
            contextManager.invalidateAnchor();
            return updated;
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
        RunProfile profile = deps.defaultProfile();
        List<ToolDefinition> tools = deps.toolCatalogSupplier().get().definitions().stream()
                .filter(def -> profile.isToolAllowed(def.name()) && profile.isMcpToolAllowed(def.name()))
                .toList();
        return contextManager.measure(
                readView,
                deps.contextPolicy(),
                profile.defaultModel(),
                effectiveSystemPrompt(profile),
                resolvePromptSections(profile),
                tools,
                0L,
                null);
    }

    /** Enqueues one inner-loop steering message; rejected while a suspension owns the session. */
    public void steer(UserMessage message) {
        Objects.requireNonNull(message, "message");
        validateAndDecodeAttachments(List.of(message), deps.defaultProfile().defaultModel());
        if (lifecycle.isClosing() || lifecycle.isClosed()) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
        ensureNoOpenSuspension();
        steeringQueue.enqueue(message);
    }

    /** Enqueues one outer-loop follow-up message; rejected while a suspension owns the session. */
    public void followUp(UserMessage message) {
        Objects.requireNonNull(message, "message");
        validateAndDecodeAttachments(List.of(message), deps.defaultProfile().defaultModel());
        if (lifecycle.isClosing() || lifecycle.isClosed()) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
        ensureNoOpenSuspension();
        followUpQueue.enqueue(message);
    }

    /** Spawns one isolated child run inheriting narrowed permissions from {@code parentRunId}. */
    public <T> ChildRunHandle<T> spawnChild(String parentRunId, ChildRunRequest<T> request) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        Objects.requireNonNull(request, "request");
        RunKey parentKey = RunKey.of(key, parentRunId);
        StoredRun parent = deps.runStore().findRun(parentKey)
                .orElseThrow(() -> JaException.invalidArgument("Unknown parent run: " + parentRunId));
        CancellationToken parentCancellation = liveCancellation(parentRunId);
        return deps.subRunExecutor().spawn(
                parentKey, parent.profile(), parent.subrunDepth(), request, parentCancellation);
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

    /** Returns whether the session has no active run or compaction permit and is still open. */
    public boolean isIdle() {
        return lifecycle.isIdle();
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
     * Bounded shutdown path detaching suspended handles without cancelling durable suspension
     * batches so another runtime instance can recover them after restart.
     */
    void closeForShutdown(Duration timeout, String abortReason) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        if (!lifecycle.tryBeginClose()) {
            return;
        }
        DefaultAgentRun<?> active;
        List<DefaultAgentRun<?>> suspended;
        synchronized (stateLock) {
            active = activeRun;
            suspended = new ArrayList<>(suspendedRunsById.values());
            suspendedRunsById.clear();
        }
        try {
            lifecycle.cancelActive(abortReason);
            for (DefaultAgentRun<?> run : suspended) {
                if (run != active) {
                    run.detachForShutdown();
                }
            }
            if (active != null) {
                active.abort(abortReason);
            }
            lifecycle.awaitIdle(timeout);
        } finally {
            lifecycle.markClosed();
            synchronized (stateLock) {
                activeRun = null;
                suspendedRunsById.clear();
                terminalCache.clear();
            }
            deps.closeListener().accept(this);
        }
    }

    /**
     * Resumes a recoverable or {@code READY}-suspended run after pre-claim validation via
     * {@link RecoveryValidator}, dispatching onto the shared executor under a fresh permit.
     */
    void resumeRun(RunKey runKey) {
        Objects.requireNonNull(runKey, "runKey");
        if (!key.equals(runKey.sessionKey())) {
            throw JaException.invalidArgument("Run key does not belong to session " + sessionId());
        }
        StoredRun stored = deps.runStore().findRun(runKey)
                .orElseThrow(() -> JaException.invalidArgument("Unknown run: " + runKey.runId()));
        RunCheckpoint checkpoint = deps.runStore().findCheckpoint(runKey).orElse(null);
        SessionSnapshot header = snapshot();
        SuspensionBatch openSuspension = deps.suspensionStore().findOpen(runKey).orElse(null);
        RecoveryValidationResult validation =
                deps.recoveryValidator().validate(stored, checkpoint, header, openSuspension);
        if (validation instanceof RecoveryValidationResult.Rejected rejected) {
            throw JaException.suspensionConflict(
                    "Recovery rejected for run '" + runKey.runId() + "' [" + rejected.code() + "]: "
                            + rejected.reason());
        }

        SessionLifecycle.SessionPermit permit =
                lifecycle.acquire(SessionLifecycle.Operation.RUN);
        boolean transferred = false;
        try {
            Instant now = deps.clock().instant();
            Optional<ExecutionFence> claimed = deps.runStore().claim(
                    runKey, deps.instanceId(), now, now.plus(deps.leaseDuration()));
            if (claimed.isEmpty()) {
                return;
            }
            ExecutionFence fence = claimed.get();
            DefaultAgentRun<?> run = reuseOrCreateLiveRun(stored, permit.cancellation());
            run.fence(fence);
            run.registerObservers();
            synchronized (stateLock) {
                activeRun = run;
                activePermit = permit;
            }
        deps.executor().execute(() -> {
                try (SessionLifecycle.SessionPermit held = permit) {
                    deps.runEngine().advance(run, fence);
                } catch (Throwable error) {
                    completeFailedUnexpectedly(run, error);
                } finally {
                    onSegmentExited(run);
                }
            });
            transferred = true;
        } finally {
            if (!transferred) {
                permit.close();
            }
        }
    }

    /**
     * Dispatches an already-claimed execution fence (for example from {@code RunRecoveryScanner})
     * under a fresh local session permit.
     */
    void advanceClaimedRun(RunKey runKey, ExecutionFence fence) {
        Objects.requireNonNull(runKey, "runKey");
        Objects.requireNonNull(fence, "fence");
        if (!key.equals(runKey.sessionKey())) {
            throw JaException.invalidArgument("Run key does not belong to session " + sessionId());
        }
        Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
        if (storedOpt.isEmpty() || storedOpt.get().state().isTerminal()) {
            return;
        }
        StoredRun stored = storedOpt.get();
        SessionLifecycle.SessionPermit permit =
                lifecycle.acquire(SessionLifecycle.Operation.RUN);
        boolean transferred = false;
        try {
            DefaultAgentRun<?> run = reuseOrCreateLiveRun(stored, permit.cancellation());
            run.fence(fence);
            run.registerObservers();
            synchronized (stateLock) {
                activeRun = run;
                activePermit = permit;
            }
            deps.executor().execute(() -> {
                try (SessionLifecycle.SessionPermit held = permit) {
                    deps.runEngine().advance(run, fence);
                } catch (Throwable error) {
                    completeFailedUnexpectedly(run, error);
                } finally {
                    onSegmentExited(run);
                }
            });
            transferred = true;
        } finally {
            if (!transferred) {
                permit.close();
            }
        }
    }

    /**
     * Starts an already-admitted child session run using the caller-provided effective profile,
     * output contract, and linked cancellation source.
     */
    <T> java.util.concurrent.CompletionStage<io.github.kongweiguang.ja.agent.subrun.ChildRunResult<T>> startChildRun(
            io.github.kongweiguang.ja.agent.store.command.ChildRunAdmission admission,
            UserMessage taskMessage,
            RunProfileSnapshot effectiveProfile,
            OutputContract<T> output,
            CancellationTokenSource childCancellation) {
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(taskMessage, "taskMessage");
        Objects.requireNonNull(effectiveProfile, "effectiveProfile");
        Objects.requireNonNull(childCancellation, "childCancellation");
        StoredRun stored = admission.initialRun();
        RunKey runKey = stored.key();
        ExecutionFence fence = admission.fence();
        SessionLifecycle.SessionPermit permit =
                lifecycle.acquire(SessionLifecycle.Operation.RUN);
        boolean transferred = false;
        try {
            RunProfile profile = resolveProfileOrDefault(effectiveProfile.profileId());
            DefaultAgentRun<T> run = createLiveRun(
                    runKey, RunState.ACCEPTED, childCancellation, output, profile, deps.maxTokens(), null);
            run.fence(fence);
            run.registerObservers();
            synchronized (stateLock) {
                activeRun = run;
                activePermit = permit;
            }
            deps.executor().execute(() -> {
                try (SessionLifecycle.SessionPermit held = permit) {
                    deps.runEngine().advance(run, fence);
                } catch (Throwable error) {
                    completeFailedUnexpectedly(run, error);
                } finally {
                    onSegmentExited(run);
                }
            });
            transferred = true;
            return run.result().thenApply(result -> new io.github.kongweiguang.ja.agent.subrun.ChildRunResult<>(
                    runKey,
                    result.state(),
                    result.finalMessage() == null ? "" : result.finalMessage().text(),
                    result.value(),
                    result.usage(),
                    result.failure()));
        } finally {
            if (!transferred) {
                permit.close();
            }
        }
    }

    /** Requests cooperative cancellation of a live, suspended, or durable run in this session. */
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
                    deps.clock(),
                    this::abortHandle);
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

    /** Dispatches an already-fenced run transitioned back to {@code RUNNING} after manual resolution. */
    private void dispatchResolvedRun(StoredRun run) {
        if (run.fence() == null || run.fence().isExpiredAt(deps.clock().instant())) {
            resumeRun(run.key());
            return;
        }
        SessionLifecycle.SessionPermit permit =
                lifecycle.acquire(SessionLifecycle.Operation.RUN);
        boolean transferred = false;
        try {
            DefaultAgentRun<?> handle = reuseOrCreateLiveRun(run, permit.cancellation());
            handle.fence(run.fence());
            handle.registerObservers();
            synchronized (stateLock) {
                activeRun = handle;
                activePermit = permit;
            }
            ExecutionFence fence = run.fence();
            deps.executor().execute(() -> {
                try (SessionLifecycle.SessionPermit held = permit) {
                    deps.runEngine().advance(handle, fence);
                } catch (Throwable error) {
                    completeFailedUnexpectedly(handle, error);
                } finally {
                    onSegmentExited(handle);
                }
            });
            transferred = true;
        } finally {
            if (!transferred) {
                permit.close();
            }
        }
    }

    /** Commits a manual compaction boundary through the atomic run start and finish protocol. */
    private void commitManualCompactionEntry(
            SessionSnapshot expectedSnapshot,
            CompactionPayload payload,
            CompactionRequest request) {
        Instant now = deps.clock().instant();
        String compactionRunId = UUID.randomUUID().toString();
        RunKey compactionRunKey = RunKey.of(key, compactionRunId);
        String compactionEntryId = UUID.randomUUID().toString();
        SessionEntry entry = SessionEntry.compaction(
                compactionEntryId,
                sessionId(),
                expectedSnapshot.tipEntryId(),
                Math.addExact(expectedSnapshot.version(), 1L),
                payload,
                now);
        RunProfileSnapshot profileSnapshot = RunProfileSnapshot.fromProfile(
                deps.defaultProfile(),
                PROFILE_VERSION,
                AgentRuntime.profileFingerprint(deps.defaultProfile()),
                key);
        ExecutionFence fence = new ExecutionFence(
                deps.instanceId(), 0L, now.plus(deps.leaseDuration()));
        StoredRun startRun = new StoredRun(
                compactionRunKey,
                RunState.RUNNING,
                ExecutionPhase.FINALIZE_RUN,
                0L,
                fence,
                compactionEntryId,
                compactionEntryId,
                profileSnapshot,
                RunAccounting.ZERO,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                now,
                now,
                null);
        RunCheckpoint checkpoint = new RunCheckpoint(
                compactionRunKey,
                0L,
                ExecutionPhase.FINALIZE_RUN,
                0,
                compactionEntryId,
                null,
                null,
                profileSnapshot,
                TurnSnapshot.initial(0),
                RunAccounting.ZERO,
                OutputProgress.none(),
                PendingQueues.empty());
        String operationKey = request.operationKey() != null
                ? OperationKeys.requireValidOperationKey(request.operationKey())
                : COMPACT_OPERATION_PREFIX + compactionRunId;
        String fingerprint = sha256Hex(
                (expectedSnapshot.version() + "|" + expectedSnapshot.tipEntryId() + "|"
                        + request.trigger().name()).getBytes(StandardCharsets.UTF_8));
        CommitResult started = deps.runStore().start(new StartRunCommand(
                key,
                expectedSnapshot.version(),
                expectedSnapshot.tipEntryId(),
                EntryBatch.single(entry),
                startRun,
                checkpoint,
                operationKey,
                fingerprint,
                fence,
                List.of(new JournalEventDraft(
                        "context.compaction_ended",
                        compactionEntryId,
                        JsonObject.builder()
                                .put("trigger", request.trigger().name())
                                .put("status", CompactionStatus.APPLIED.name())
                                .build()))));
        if (started.idempotentReplay()) {
            return;
        }
        StoredRun active = started.run();
        Instant finishTime = deps.clock().instant();
        StoredRun terminal = new StoredRun(
                compactionRunKey,
                RunState.COMPLETED,
                ExecutionPhase.FINALIZE_RUN,
                Math.addExact(active.revision(), 1L),
                null,
                active.firstEntryId(),
                compactionEntryId,
                active.profile(),
                active.accounting(),
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                active.createdAt(),
                finishTime,
                finishTime);
        deps.runStore().commit(new RunCommit.FinishRun(
                compactionRunKey,
                active.revision(),
                compactionEntryId,
                active.fence(),
                EntryBatch.of(List.of()),
                terminal,
                null,
                null,
                null,
                List.of()));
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
        return new DefaultAgentRun<>(
                runKey,
                initialState,
                deps.liveEventChannel(),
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
    }

    /**
     * Reuses a pinned live suspended run handle so callers awaiting the original
     * {@code AgentRun.result()} and live event stream continue receiving resumed updates seamlessly.
     */
    private DefaultAgentRun<?> reuseOrCreateLiveRun(
            StoredRun stored, CancellationToken permitCancellation) {
        DefaultAgentRun<?> existing;
        synchronized (stateLock) {
            existing = suspendedRunsById.remove(stored.runId());
        }
        if (existing != null
                && !existing.state().isTerminal()
                && !existing.cancellation().isCancelled()) {
            permitCancellation.onCancel(
                    () -> existing.cancellationSource().cancel(permitCancellation.reason()));
            return existing;
        }
        OutputContract<?> contract = resolveRegisteredContract(stored);
        RunProfile profile = resolveProfileOrDefault(stored.profile().profileId());
        return createWildcardRun(
                stored.key(),
                RunState.RUNNING,
                permitCancellation,
                contract,
                profile,
                deps.maxTokens(),
                null);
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

    /** Resolves a registered profile id for resumed or child runs, falling back to the default profile. */
    private RunProfile resolveProfileOrDefault(String profileId) {
        if (profileId == null || profileId.isBlank()) {
            return deps.defaultProfile();
        }
        return deps.profileResolver().apply(profileId).orElse(deps.defaultProfile());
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
    private void onSegmentExited(DefaultAgentRun<?> run) {
        SessionLifecycle.SessionPermit toRelease;
        synchronized (stateLock) {
            toRelease = detachActivePermitLocked(run);
            if (run.state() == RunState.SUSPENDED) {
                suspendedRunsById.put(run.runId(), run);
            } else if (run.state().isTerminal()) {
                suspendedRunsById.remove(run.runId());
                cacheTerminalLocked(run);
            }
        }
        if (toRelease != null) {
            toRelease.close();
        }
    }

    /**
     * Releases the session write slot before publishing {@code SUSPENDED} or
     * {@code OUTCOME_UNKNOWN} so callers waking up on state changes never hit {@code SessionBusy}.
     */
    private void onRunParked(DefaultAgentRun<?> run) {
        SessionLifecycle.SessionPermit toRelease;
        synchronized (stateLock) {
            toRelease = detachActivePermitLocked(run);
            if (run.state() == RunState.SUSPENDED || !run.state().isTerminal()) {
                suspendedRunsById.put(run.runId(), run);
            }
        }
        if (toRelease != null) {
            toRelease.close();
        }
    }

    /** Moves terminal runs into the bounded LRU cache and releases the slot before completing the future. */
    private void onRunTerminal(DefaultAgentRun<?> run) {
        SessionLifecycle.SessionPermit toRelease;
        synchronized (stateLock) {
            toRelease = detachActivePermitLocked(run);
            suspendedRunsById.remove(run.runId());
            cacheTerminalLocked(run);
        }
        if (toRelease != null) {
            toRelease.close();
        }
    }

    /** Clears {@code activeRun} and returns its permit for idempotent release outside the monitor. */
    private SessionLifecycle.SessionPermit detachActivePermitLocked(DefaultAgentRun<?> run) {
        if (activeRun != run) {
            return null;
        }
        activeRun = null;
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

    /** Handles abort requests routed from non-executing handles without leaking active slots. */
    private void abortHandle(DefaultAgentRun<?> run, String reason) {
        RunKey runKey = run.runKey();
        if (run.state().isTerminal()) {
            return;
        }
        if (run.state() == RunState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "Cannot abort a run in OUTCOME_UNKNOWN; resolve it via "
                            + "resolveUnknownOutcome(TERMINATE_RUN)");
        }
        Optional<StoredRun> storedOpt = deps.runStore().findRun(runKey);
        if (storedOpt.isEmpty() || storedOpt.get().state().isTerminal()) {
            return;
        }
        StoredRun stored = storedOpt.get();
        if (stored.state() == RunState.OUTCOME_UNKNOWN) {
            throw JaException.runOutcomeUnknown(
                    "Cannot abort a run in OUTCOME_UNKNOWN; resolve it via "
                            + "resolveUnknownOutcome(TERMINATE_RUN)");
        }
        try {
            Instant now = deps.clock().instant();
            String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(reason, MAX_DIAGNOSTIC_CHARS);
            if (stored.state() == RunState.SUSPENDED) {
                Optional<SuspensionBatch> openBatch = deps.suspensionStore().findOpen(runKey);
                if (openBatch.isPresent() && openBatch.get().state() == SuspensionState.OPEN) {
                    deps.suspensionStore().cancelOpen(runKey, "user:abort", safeReason, now);
                }
            }
            ExecutionFence effectiveFence = stored.fence();
            boolean claimedNow = false;
            if (effectiveFence == null) {
                effectiveFence = deps.runStore()
                        .claim(runKey, deps.instanceId(), now, now.plus(deps.leaseDuration()))
                        .orElse(null);
                claimedNow = effectiveFence != null;
            }
            if (effectiveFence == null) {
                return;
            }
            if (claimedNow) {
                stored = deps.runStore().findRun(runKey).orElse(stored);
                if (stored.state().isTerminal()) {
                    return;
                }
            }
            String tipEntryId = snapshot().tipEntryId();
            if (stored.state() != RunState.CANCEL_REQUESTED
                    && !stored.state().canTransitionTo(RunState.CANCELLED)
                    && stored.state().canTransitionTo(RunState.CANCEL_REQUESTED)) {
                RunCheckpoint existingCp = deps.runStore().findCheckpoint(runKey).orElse(null);
                RunCheckpoint cancelCp = existingCp != null
                        ? new RunCheckpoint(
                                existingCp.key(),
                                Math.addExact(stored.revision(), 1L),
                                ExecutionPhase.FINALIZE_RUN,
                                existingCp.turnIndex(),
                                existingCp.expectedTipEntryId(),
                                existingCp.assistantEntryId(),
                                existingCp.batchId(),
                                existingCp.profile(),
                                existingCp.turn(),
                                existingCp.accounting(),
                                existingCp.output(),
                                existingCp.queues())
                        : new RunCheckpoint(
                                runKey,
                                Math.addExact(stored.revision(), 1L),
                                ExecutionPhase.FINALIZE_RUN,
                                0,
                                tipEntryId,
                                null,
                                null,
                                stored.profile(),
                                TurnSnapshot.initial(0),
                                stored.accounting(),
                                OutputProgress.none(),
                                PendingQueues.empty());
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
            StoredRun terminal = new StoredRun(
                    runKey,
                    RunState.CANCELLED,
                    ExecutionPhase.FINALIZE_RUN,
                    Math.addExact(stored.revision(), 1L),
                    null,
                    stored.firstEntryId(),
                    stored.finalEntryId(),
                    stored.profile(),
                    stored.accounting(),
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
                    now);
            deps.runStore().commit(new RunCommit.FinishRun(
                    runKey,
                    stored.revision(),
                    tipEntryId,
                    effectiveFence,
                    EntryBatch.of(List.of()),
                    terminal,
                    terminal.errorCode(),
                    safeReason,
                    null,
                    List.of()));
            AgentResult<Object> result = new AgentResult<>(
                    runKey,
                    RunState.CANCELLED,
                    null,
                    null,
                    stored.accounting().consumedUsage(),
                    stored.accounting(),
                    stored.accounting().turnCount(),
                    stored.accounting().activeDuration(),
                    JaException.cancelled(safeReason),
                    safeReason);
            run.complete(result);
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to durably abort run {} in session {}: {}",
                    run.runId(),
                    sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), MAX_DIAGNOSTIC_CHARS));
        }
    }

    /** Completes a run handle as failed when an unexpected exception escapes the engine boundary. */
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
        run.complete(result);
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
        Optional<AgentRun<?>> existing = findRun(stored.runId());
        if (existing.isPresent()) {
            return (AgentRun<T>) existing.get();
        }
        OutputContract<T> contract = requestedContract != null
                ? requestedContract
                : (OutputContract<T>) resolveRegisteredContract(stored);
        return DefaultAgentRun.restoredSnapshot(
                stored, contract, deps.liveEventChannel(), deps.clock(), this::abortHandle);
    }

    /** Returns a live active or suspended run handle without inspecting the terminal LRU cache. */
    private DefaultAgentRun<?> liveOrSuspendedLocked(String runId) {
        if (activeRun != null && activeRun.runId().equals(runId)) {
            return activeRun;
        }
        return suspendedRunsById.get(runId);
    }

    /** Returns the cooperative cancellation token of a live parent run, or {@link CancellationToken#none()}. */
    private CancellationToken liveCancellation(String runId) {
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

    /** Resolves the requested registered profile, falling back to the default profile when null. */
    private RunProfile resolveProfile(String profileId) {
        if (profileId == null) {
            return deps.defaultProfile();
        }
        return deps.profileResolver().apply(profileId)
                .orElseThrow(() -> JaException.invalidArgument("Unknown run profile: " + profileId));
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
     * Merges per-run narrowing options onto the registered profile without ever permitting model
     * or tool escalation beyond the profile ceiling.
     */
    private RunProfileSnapshot freezeEffectiveProfile(
            RunProfile profile, RunOptions options, OutputContract<?> output) {
        RunOptions effectiveOptions = options == null ? RunOptions.empty() : options;
        ModelRef defaultModel = profile.defaultModel();
        List<ModelRef> candidateModels = profile.candidateModels();
        if (effectiveOptions.model() != null) {
            if (!profile.isModelAllowed(effectiveOptions.model())) {
                throw JaException.executionRejected(
                        "Requested model is outside profile '" + profile.id() + "' candidateModels");
            }
            defaultModel = effectiveOptions.model();
            candidateModels = List.of(defaultModel);
        }
        Set<String> allowedTools = profile.allowedTools();
        if (effectiveOptions.toolAllowlist() != null && !effectiveOptions.toolAllowlist().isEmpty()) {
            if (!profile.allowedTools().isEmpty()) {
                for (String tool : effectiveOptions.toolAllowlist()) {
                    if (!profile.allowedTools().contains(tool)) {
                        throw JaException.executionRejected(
                                "Requested tool '" + tool + "' is outside profile '"
                                        + profile.id() + "' allowedTools");
                    }
                }
            }
            allowedTools = effectiveOptions.toolAllowlist();
        }
        String outputContractId = output != null ? output.id() : profile.defaultOutputContractId();
        RunBudget budget = RunBudget.narrow(profile.defaultBudget(), effectiveOptions.budget());
        PromptCachePolicy cachePolicy = effectiveOptions.cachePolicy() != null
                ? effectiveOptions.cachePolicy()
                : profile.cachePolicy();
        ThinkingLevel thinkingLevel = effectiveOptions.thinkingLevel() != null
                ? effectiveOptions.thinkingLevel()
                : profile.thinkingLevel();
        String fingerprint = AgentRuntime.profileFingerprint(profile);
        return new RunProfileSnapshot(
                profile.id(),
                PROFILE_VERSION,
                fingerprint,
                key,
                defaultModel,
                candidateModels,
                allowedTools,
                profile.mcpServerIds(),
                budget,
                profile.toolExecutionPolicy(),
                profile.loopGuardPolicy(),
                cachePolicy,
                thinkingLevel,
                profile.subRunPolicy(),
                outputContractId);
    }

    /** Computes a deterministic request fingerprint detecting conflicting idempotent start reuse. */
    private static String computeStartFingerprint(
            RunProfileSnapshot profile,
            String contractId,
            String contractFingerprint,
            UserMessage message) {
        UserMessage canonicalMessage = new UserMessage(message.content(), Instant.EPOCH);
        String material = profile.fingerprint()
                + "|" + (contractId == null ? "" : contractId)
                + "|" + (contractFingerprint == null ? "" : contractFingerprint)
                + "|" + MessageCodec.toJson(canonicalMessage);
        return sha256Hex(material.getBytes(StandardCharsets.UTF_8));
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
     * Completes and evicts a parked {@code OUTCOME_UNKNOWN} run handle when an operator resolves
     * it via {@code TERMINATE_RUN}, freeing the session slot so subsequent runs proceed immediately.
     */
    private void completeAndEvictParkedRun(StoredRun terminalRun, String reason) {
        DefaultAgentRun<?> parked;
        synchronized (stateLock) {
            parked = suspendedRunsById.remove(terminalRun.runId());
            if (parked == null && activeRun != null && activeRun.runId().equals(terminalRun.runId())) {
                parked = activeRun;
            }
        }
        if (parked == null) {
            return;
        }
        String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(reason, MAX_DIAGNOSTIC_CHARS);
        JaException failure = JaException.runOutcomeUnknown(safeReason);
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
        parked.complete(terminalResult);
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
        SessionSnapshot sessionSnapshot = snapshot();
        long watermark = deps.eventJournal().highWatermark(stored.key());
        return Optional.of(new CommitResult(
                sessionSnapshot, stored, existingCheckpoint, watermark, true));
    }

    /** Builds the updated {@link ToolIntent} reflecting an operator disposition. */
    private static ToolIntent buildResolvedIntent(
            ToolIntent current,
            OutcomeResolutionRequest request,
            ExecutionFence fence,
            Instant now) {
        ToolIntentState nextState;
        ToolResult nextResult;
        switch (request.disposition()) {
            case CONFIRM_SUCCEEDED -> {
                nextState = ToolIntentState.SUCCEEDED;
                nextResult = request.confirmedResult();
            }
            case CONFIRM_FAILED -> {
                nextState = ToolIntentState.FAILED;
                nextResult = request.confirmedResult();
            }
            case AUTHORIZE_RETRY -> {
                nextState = ToolIntentState.PREPARED;
                nextResult = null;
            }
            case TERMINATE_RUN -> {
                nextState = ToolIntentState.FAILED;
                nextResult = new ToolResult(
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
                nextResult,
                request.actor(),
                request.reason(),
                now);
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
