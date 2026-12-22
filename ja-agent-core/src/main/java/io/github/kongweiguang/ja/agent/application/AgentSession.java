/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.application.media.ValidatedAttachment;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.json.JsonValue;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentContent;
import io.github.kongweiguang.ja.ai.domain.model.AttachmentLimits;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.DocumentContent;
import io.github.kongweiguang.ja.ai.domain.model.ImageContent;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.ModelCapabilities;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.ToolDefinition;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.CancellationTokenSource;
import io.github.kongweiguang.ja.agent.application.output.StructuredOutputValidator;
import io.github.kongweiguang.ja.agent.application.output.ValidationOutcome;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalPort;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.context.CompactionRequest;
import io.github.kongweiguang.ja.agent.domain.context.CompactionResult;
import io.github.kongweiguang.ja.agent.domain.context.ContextPolicy;
import io.github.kongweiguang.ja.agent.domain.context.ContextProjection;
import io.github.kongweiguang.ja.agent.domain.context.ContextUsage;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.output.OutputStrategyMode;
import io.github.kongweiguang.ja.agent.domain.output.OutputViolation;
import io.github.kongweiguang.ja.agent.domain.output.StructuredAgentRun;
import io.github.kongweiguang.ja.agent.domain.output.StructuredResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentRef;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentResolver;
import io.github.kongweiguang.ja.agent.domain.session.AttachmentWriter;
import io.github.kongweiguang.ja.agent.domain.session.ChildRunAdmission;
import io.github.kongweiguang.ja.agent.domain.session.CompactionPayload;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.EntryType;
import io.github.kongweiguang.ja.agent.domain.session.FollowUpQueue;
import io.github.kongweiguang.ja.agent.domain.session.MessageCodec;
import io.github.kongweiguang.ja.agent.domain.session.OperationKeys;
import io.github.kongweiguang.ja.agent.domain.session.PostToolCheckpoint;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionBusyException;
import io.github.kongweiguang.ja.agent.domain.session.SessionConflictException;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionNotFoundException;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.SessionTree;
import io.github.kongweiguang.ja.agent.domain.session.SteeringQueue;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredAttachment;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunHandle;
import io.github.kongweiguang.ja.agent.domain.subrun.ChildRunRequest;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Session facade enforcing serial execution slots, waiting-approval suspension, typed structured
 * runs, sub-run handles, durable entry/attachment persistence, and fast shutdown detachment.
 *
 * @author kongweiguang
 */
public final class AgentSession implements AutoCloseable, ApprovalPort {
    private static final Logger LOGGER = LoggerFactory.getLogger(AgentSession.class);
    private static final int MAX_CACHED_TERMINAL_RUNS = 64;
    private static final String SYNTHETIC_OPERATION_PREFIX = "ja-auto-run:";

    private final AgentRuntime runtime;
    private final SessionKey key;
    private final SessionStore store;
    private final Consumer<AgentSession> closeListener;
    private final Object lock = new Object();
    private final SteeringQueue steeringQueue = new SteeringQueue();
    private final FollowUpQueue followUpQueue = new FollowUpQueue();
    /** Access-ordered run cache guarded by {@link #lock}; only terminal entries are evicted. */
    private final LinkedHashMap<String, AgentRun> runsById =
            new LinkedHashMap<>(MAX_CACHED_TERMINAL_RUNS + 1, 0.75f, true);
    /** Operation-key bindings of cached runs, kept in lockstep with {@link #runsById}. */
    private final Map<String, String> operationKeysByRunId = new HashMap<>();
    /** Live handles for runs currently waiting for human approval, keyed by run id. */
    private final Map<String, DefaultAgentRun> suspendedRunsById = new LinkedHashMap<>();
    /** Active child handles per parent run id, used for cascade cancellation. */
    private final Map<String, List<ChildRunHandle>> activeChildrenByParentRunId = new HashMap<>();
    /** Explicit structured-output contracts bound via restoreStructured, keyed by run id. */
    private final Map<String, OutputContract<?>> explicitContractsByRunId = new HashMap<>();
    private final StructuredOutputValidator structuredOutputValidator = new StructuredOutputValidator();
    private final ContextManager contextManager;

    private DefaultAgentRun activeRun;
    private DefaultAgentRun lastRun;
    private boolean manualCompacting;
    private CancellationTokenSource activeManualCompactionCancellation;
    private boolean closing;
    private boolean closed;

    /** Creates a facade whose durable state remains owned by the configured store. */
    AgentSession(AgentRuntime runtime, SessionKey key, Consumer<AgentSession> closeListener) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        this.key = Objects.requireNonNull(key, "key");
        store = runtime.sessionStore();
        this.closeListener = Objects.requireNonNull(closeListener, "closeListener");
        this.contextManager = new ContextManager(runtime.tokenEstimator());
    }

    /** Returns the tenant-scoped session key. */
    public SessionKey key() {
        return key;
    }

    /** Returns the global session identity. */
    public String sessionId() {
        return key.sessionId();
    }

    /** Starts a text prompt without an idempotency key. */
    public AgentRun prompt(String text) {
        return prompt(UserMessage.text(text), null);
    }

    /** Starts a user prompt without an idempotency key. */
    public AgentRun prompt(UserMessage message) {
        return prompt(message, null);
    }

    /**
     * Starts one serial run or returns the existing live, suspended, or restored run for an
     * idempotency key.
     *
     * <p>The initial message, attachments, operation binding, and accepted durable run record commit
     * as one store transaction. Same-key retries take precedence over busy checks so callers can
     * safely observe a run which is executing or waiting for approval.
     */
    public AgentRun prompt(UserMessage message, String operationKey) {
        Objects.requireNonNull(message, "message");
        String normalizedOperationKey = normalizeOperationKey(operationKey);
        synchronized (lock) {
            ensureAvailableLocked();
            if (normalizedOperationKey != null) {
                Optional<String> existingRunId =
                        store.findRunIdByOperationKey(key, normalizedOperationKey);
                if (existingRunId.isPresent()) {
                    return existingRunForOperationLocked(existingRunId.get(), normalizedOperationKey);
                }
            }
            ensureNoActiveOrWaitingRunLocked();
            return startRunInternal(
                    message,
                    normalizedOperationKey,
                    null,
                    0,
                    null,
                    null,
                    null);
        }
    }

    /** Starts a strongly typed structured run without an idempotency key. */
    public <T> StructuredAgentRun<T> promptStructured(
            UserMessage message, OutputContract<T> contract) {
        return promptStructured(message, contract, null);
    }

    /**
     * Starts a structured run or returns the verified restored/live structured handle for an
     * existing operation key.
     *
     * <p>Idempotent retries restore the exact durable run only when its persisted contract identity
     * and fingerprint match the supplied contract.
     */
    public <T> StructuredAgentRun<T> promptStructured(
            UserMessage message, OutputContract<T> contract, String operationKey) {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(contract, "contract");
        String normalizedOperationKey = normalizeOperationKey(operationKey);
        synchronized (lock) {
            ensureAvailableLocked();
            if (normalizedOperationKey != null) {
                Optional<String> existingRunId =
                        store.findRunIdByOperationKey(key, normalizedOperationKey);
                if (existingRunId.isPresent()) {
                    return restoreStructuredLocked(existingRunId.get(), contract);
                }
            }
            ensureNoActiveOrWaitingRunLocked();
            AgentRun started = startRunInternal(
                    message,
                    normalizedOperationKey,
                    contract,
                    0,
                    null,
                    null,
                    null);
            @SuppressWarnings("unchecked")
            StructuredAgentRun<T> structured = (StructuredAgentRun<T>) started;
            return structured;
        }
    }

    /**
     * Restores a typed structured run handle by run identity after verifying the contract identity
     * and fingerprint against durable state; persisted strings are never used to load classes.
     */
    public <T> StructuredAgentRun<T> restoreStructured(String runId, OutputContract<T> contract) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(contract, "contract");
        synchronized (lock) {
            ensureAvailableLocked();
            return restoreStructuredLocked(runId, contract);
        }
    }

    /** Enqueues one inner-loop steering text message. */
    public void steer(String text) {
        steer(UserMessage.text(text));
    }

    /** Enqueues one inner-loop steering message; rejected while an approval wait owns the session. */
    public void steer(UserMessage message) {
        Objects.requireNonNull(message, "message");
        validateIncomingMessages(List.of(message));
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNotWaitingApprovalLocked();
            steeringQueue.enqueue(message);
        }
    }

    /** Enqueues one outer-loop follow-up text message. */
    public void followUp(String text) {
        followUp(UserMessage.text(text));
    }

    /** Enqueues one outer-loop follow-up; rejected while an approval wait owns the session. */
    public void followUp(UserMessage message) {
        Objects.requireNonNull(message, "message");
        validateIncomingMessages(List.of(message));
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNotWaitingApprovalLocked();
            followUpQueue.enqueue(message);
        }
    }

    /**
     * Aborts the actively executing run and its children, or cancels a waiting approval batch and
     * its children when the session is suspended.
     *
     * <p>Both this entry point and {@link #abortRun(DefaultAgentRun, String)} funnel through one
     * lifecycle-coordinated transition that holds {@link #lock} continuously while marking
     * cancellation intent and committing durable batch transitions, so a run can never slip into
     * {@code suspendBatch} between cancellation inspection and cancellation publication.
     */
    public void abort(String reason) {
        String effectiveReason = reason == null || reason.isBlank() ? "Cancelled" : reason;
        synchronized (lock) {
            abortUnifiedLocked(null, effectiveReason);
        }
    }

    /**
     * Unified abort entry used by {@link DefaultAgentRun#abort(String)} so a suspended run without
     * an executing segment durably cancels its open batch and completes the handle as cancelled.
     */
    void abortRun(DefaultAgentRun run, String reason) {
        Objects.requireNonNull(run, "run");
        String effectiveReason = reason == null || reason.isBlank() ? "Cancelled" : reason;
        synchronized (lock) {
            abortUnifiedLocked(run, effectiveReason);
        }
    }

    /** Single serialized abort transition covering active, suspended, and waiting batch states. */
    private void abortUnifiedLocked(DefaultAgentRun targetRun, String effectiveReason) {
        if (targetRun != null) {
            if (targetRun.state().isTerminal()) {
                return;
            }
            boolean isActive = activeRun == targetRun;
            // Mark cancellation intent before any other durable transition or lock release.
            targetRun.requestCancellationOnly(effectiveReason);
            List<ChildRunHandle> children = activeChildrenLocked(targetRun.runId());
            abortChildrenQuietly(children, effectiveReason);
            cascadeDurableChildrenQuietly(targetRun.runId(), effectiveReason);
            if (isActive && targetRun.state() != RunState.WAITING_APPROVAL) {
                return;
            }
            runtime.approvalCoordinator().abortWaiting(this, effectiveReason);
            durablyCancelNonTerminalRunQuietly(targetRun.runId(), effectiveReason);
            return;
        }
        DefaultAgentRun active = activeRun;
        if (active != null && !active.state().isTerminal()) {
            active.requestCancellationOnly(effectiveReason);
            List<ChildRunHandle> children = activeChildrenLocked(active.runId());
            abortChildrenQuietly(children, effectiveReason);
            cascadeDurableChildrenQuietly(active.runId(), effectiveReason);
            return;
        }
        List<String> waitingRunIds = new ArrayList<>(suspendedRunsById.keySet());
        store.findOpenBatch(key).ifPresent(batch -> {
            String runId = batch.batch().continuation().runId();
            if (!waitingRunIds.contains(runId)) {
                waitingRunIds.add(runId);
            }
        });
        for (String runId : waitingRunIds) {
            DefaultAgentRun live = liveOrSuspendedLocked(runId);
            if (live != null) {
                live.requestCancellationOnly(effectiveReason);
            }
            abortChildrenQuietly(activeChildrenLocked(runId), effectiveReason);
            cascadeDurableChildrenQuietly(runId, effectiveReason);
        }
        if (!waitingRunIds.isEmpty()) {
            runtime.approvalCoordinator().abortWaiting(this, effectiveReason);
            for (String runId : waitingRunIds) {
                durablyCancelNonTerminalRunQuietly(runId, effectiveReason);
            }
        }
    }

    /**
     * Durably cancels a non-terminal run that has no open approval batch so persisted accepted or
     * running children cannot remain suspended forever after a restart cascade cancellation.
     */
    private void durablyCancelNonTerminalRunQuietly(String runId, String reason) {
        try {
            Optional<StoredRun> storedOpt = store.findRun(key, runId);
            if (storedOpt.isEmpty() || storedOpt.get().state().isTerminal()) {
                return;
            }
            if (store.findOpenBatch(key).isPresent()) {
                return;
            }
            StoredRun existing = storedOpt.get();
            Instant now = runtime.clock().instant();
            String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(reason, 1_024);
            StoredRun terminal = new StoredRun(
                    key,
                    runId,
                    RunState.CANCELLED,
                    existing.version() + 1L,
                    existing.firstEntryId(),
                    existing.finalEntryId(),
                    existing.turns(),
                    existing.totalUsage(),
                    existing.activeDuration(),
                    existing.outputContractId(),
                    existing.outputContractFingerprint(),
                    existing.parentSessionId(),
                    existing.parentRunId(),
                    existing.depth(),
                    JaException.cancelled(safeReason).errorCode().code(),
                    safeReason,
                    existing.createdAt(),
                    now,
                    now);
            SessionSnapshot snapshot = snapshot();
            String operationKey = operationKeysByRunId.get(runId);
            String storeOperationKey = operationKey != null
                    ? operationKey
                    : syntheticOperationKey(runId);
            store.finishRunOwned(
                    key,
                    snapshot.version(),
                    snapshot.tipEntryId(),
                    EntryBatch.of(List.of()),
                    terminal,
                    storeOperationKey,
                    existing.executionOwnership());
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to durably cancel run {} in session {}: {}",
                    runId,
                    sessionId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
        }
    }

    /**
     * Cascades cancellation to durable non-terminal children discovered through
     * {@code findChildRuns}, opening each child session so suspended children without a live
     * handle after restart are still durably cancelled recursively.
     */
    void cascadeDurableChildrenQuietly(String parentRunId, String reason) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        List<StoredRun> children;
        try {
            children = store.findChildRuns(key, parentRunId);
        } catch (RuntimeException error) {
            LOGGER.warn(
                    "Failed to list durable child runs for parent {}: {}",
                    parentRunId,
                    SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
            return;
        }
        for (StoredRun child : children) {
            if (child.state().isTerminal()) {
                continue;
            }
            try {
                SessionKey childKey = child.sessionKey();
                Optional<AgentSession> childSessionOpt = runtime.findSession(childKey);
                if (childSessionOpt.isPresent()) {
                    AgentSession childSession = childSessionOpt.get();
                    childSession.cascadeDurableChildrenQuietly(child.runId(), reason);
                    childSession.abortWaitingAndRun(child.runId(), reason);
                }
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed to cascade abort to durable child run {}: {}",
                        child.runId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
            }
        }
    }

    /** Cancels one persisted child run and its waiting batch inside an opened child session. */
    private void abortWaitingAndRun(String runId, String reason) {
        synchronized (lock) {
            DefaultAgentRun live = liveOrSuspendedLocked(runId);
            if (live != null && !live.state().isTerminal()) {
                abortRun(live, reason);
                return;
            }
            runtime.approvalCoordinator().abortWaiting(this, reason);
            durablyCancelNonTerminalRunQuietly(runId, reason);
            cascadeDurableChildrenQuietly(runId, reason);
        }
    }

    /**
     * Waits only until the actively executing run releases the execution slot.
     *
     * <p>A run suspended for approval has already released its execution slot, so this method
     * returns immediately while its result future remains incomplete.
     */
    public void waitForIdle() {
        DefaultAgentRun terminalRun = null;
        synchronized (lock) {
            while (activeRun != null && !closing && !closed) {
                try {
                    lock.wait();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw JaException.cancelled("Interrupted while waiting for session idle", error);
                }
            }
            if (activeRun == null && lastRun != null && lastRun.state().isTerminal()) {
                terminalRun = lastRun;
            }
        }
        if (terminalRun != null) {
            terminalRun.result().toCompletableFuture().join();
        }
    }

    /** Returns a current context-usage snapshot computed without loading attachment bytes. */
    public ContextUsage contextUsage() {
        SessionTree tree = tree();
        return contextManager.measure(
                tree,
                runtime.contextPolicy(),
                runtime.model(),
                runtime.systemPrompt(),
                runtime.promptSections(),
                runtime.effectiveToolDefinitions(0),
                0L,
                null);
    }

    /** Manually compacts an idle session at a safe boundary, ignoring only the automatic threshold. */
    public Optional<CompactionPayload> compact() {
        CompactionResult result = compact(CompactionRequest.manual());
        return result instanceof CompactionResult.Applied applied
                ? Optional.of(applied.payload())
                : Optional.empty();
    }

    /**
     * Manually compacts an idle session without holding the lifecycle lock across summarization
     * I/O, committing strictly against the snapshot captured before summarization began.
     */
    public CompactionResult compact(CompactionRequest request) {
        Objects.requireNonNull(request, "request");
        CancellationTokenSource cancellationSource;
        SessionTree tree;
        SessionSnapshot expectedSnapshot;
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNoActiveOrWaitingRunLocked();
            manualCompacting = true;
            cancellationSource = new CancellationTokenSource();
            activeManualCompactionCancellation = cancellationSource;
            tree = tree();
            expectedSnapshot = tree.snapshot();
        }
        try {
            ContextPolicy policy = runtime.contextPolicy();
            List<ToolDefinition> tools = runtime.effectiveToolDefinitions(0);
            ContextUsage usage = contextManager.measure(
                    tree,
                    policy,
                    runtime.model(),
                    runtime.systemPrompt(),
                    runtime.promptSections(),
                    tools,
                    0L,
                    null);
            long fixedRequestTokens = contextManager.fixedRequestTokens(
                    runtime.systemPrompt(), runtime.promptSections(), tools, 0L);
            CompactionResult result = runtime.compactionStrategy().compact(
                    tree,
                    policy,
                    request,
                    fixedRequestTokens,
                    usage.effectiveInputTokens(),
                    usage.source(),
                    cancellationSource);
            if (result instanceof CompactionResult.Skipped skipped) {
                return skipped;
            }
            CompactionResult.Applied applied = (CompactionResult.Applied) result;
            cancellationSource.throwIfCancelled();
            String compactionEntryId = UUID.randomUUID().toString();
            synchronized (lock) {
                ensureNotClosedLocked();
                cancellationSource.throwIfCancelled();
                ensureNoActiveOrWaitingRunDuringManualCompactLocked();
                SessionEntry entry = SessionEntry.compaction(
                        compactionEntryId,
                        sessionId(),
                        expectedSnapshot.tipEntryId(),
                        expectedSnapshot.version() + 1L,
                        applied.payload(),
                        runtime.clock().instant());
                store.appendEntries(
                        key, expectedSnapshot.version(), expectedSnapshot.tipEntryId(), List.of(entry));
                contextManager.invalidateAnchor();
            }
            return new CompactionResult.Applied(
                    compactionEntryId, applied.payload(), applied.trigger());
        } finally {
            synchronized (lock) {
                if (activeManualCompactionCancellation == cancellationSource) {
                    activeManualCompactionCancellation = null;
                    manualCompacting = false;
                }
                lock.notifyAll();
            }
        }
    }

    /** Switches this session's tip to an existing entry without copying historical nodes. */
    public SessionSnapshot branch(String targetEntryId) {
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNoActiveOrWaitingRunLocked();
            SessionSnapshot snapshot = snapshot();
            SessionSnapshot updated = store.switchTip(key, snapshot.version(), targetEntryId);
            contextManager.invalidateAnchor();
            return updated;
        }
    }

    /** Returns a fresh read-only tree projection from the store. */
    public SessionTree tree() {
        return new SessionTree(snapshot(), store.loadEntries(key));
    }

    /** Returns the latest durable session header. */
    public SessionSnapshot snapshot() {
        return store.findSession(key).orElseThrow(() -> new SessionNotFoundException(sessionId()));
    }

    /** Returns the actively executing run when one currently owns the execution slot. */
    public Optional<AgentRun> activeRun() {
        synchronized (lock) {
            return Optional.ofNullable(activeRun);
        }
    }

    /** Returns the safe view of the session's open approval batch, if any. */
    @Override
    public Optional<ApprovalBatchView> pendingApprovals() {
        return runtime.approvalCoordinator().pendingApprovals(this);
    }

    /** Records one human approval decision and returns the run handle once the batch resumes. */
    @Override
    public AgentRun resume(ApprovalSubmission submission, String decidedBy) {
        return runtime.approvalCoordinator().submit(this, submission, decidedBy);
    }

    /** Resumes a persisted ready batch or returns the run handle owning the specified run. */
    @Override
    public AgentRun resume(String runId) {
        return runtime.approvalCoordinator().resumeReady(this, runId);
    }

    /** Expires due approvals from trusted scheduling and resumes or closes the affected batch. */
    @Override
    public Optional<AgentRun> expireApprovals(Instant now) {
        return runtime.approvalCoordinator().expireApprovals(this, now);
    }

    /** Spawns one child run in its own session through the runtime's sub-run executor. */
    public ChildRunHandle spawnChild(String parentRunId, ChildRunRequest request) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        Objects.requireNonNull(request, "request");
        return runtime.subRunExecutor().spawn(this, parentRunId, request);
    }

    /** Finds a live, suspended, cached, or durable run by run identity. */
    public Optional<AgentRun> findRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        synchronized (lock) {
            DefaultAgentRun live = liveOrSuspendedLocked(runId);
            if (live != null) {
                return Optional.of(live);
            }
            AgentRun cached = runsById.get(runId);
            if (cached != null) {
                return Optional.of(cached);
            }
            Optional<StoredRun> storedOpt = store.findRun(key, runId);
            if (storedOpt.isEmpty() || !storedOpt.get().state().isTerminal()) {
                return Optional.empty();
            }
            StoredRun stored = storedOpt.get();
            if (stored.outputContractId() != null) {
                Optional<OutputContract<?>> registered = runtime
                        .findOutputContract(stored.outputContractId())
                        .filter(contract -> contract.fingerprint()
                                .equals(stored.outputContractFingerprint()));
                if (registered.isPresent()) {
                    return Optional.of(restoredStructuredWildcard(stored, registered.get()));
                }
            }
            return Optional.of(new RestoredAgentRun(this, stored));
        }
    }

    /** Bridges wildcard contract capture to the typed structured restoration path. */
    private <T> StructuredAgentRun<T> restoredStructuredWildcard(
            StoredRun stored, OutputContract<T> contract) {
        return restoredStructuredFromStored(stored, contract);
    }

    /** Aborts active work, waits up to the runtime shutdown timeout, and removes this facade from cache. */
    @Override
    public void close() {
        close(runtime.shutdownTimeout());
    }

    /** Aborts active work and waits only up to the explicit finite timeout before releasing session state. */
    public void close(Duration timeout) {
        closeForShutdown(timeout, "Session closed");
    }

    /**
     * Shared bounded closure path used by runtime shutdown and explicit session closure.
     *
     * <p>Only an actively executing run is aborted. Runs suspended at a durable approval checkpoint
     * detach their local observers and in-memory references without cancelling their durable
     * approval batches so another runtime can resume them after restart.
     */
    void closeForShutdown(Duration timeout, String abortReason) {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative()) {
            throw JaException.invalidArgument("timeout cannot be negative");
        }
        DefaultAgentRun active;
        CancellationTokenSource manualCompactionCancellation;
        List<DefaultAgentRun> suspended;
        synchronized (lock) {
            if (closed || closing) {
                return;
            }
            closing = true;
            active = activeRun;
            manualCompactionCancellation = activeManualCompactionCancellation;
            suspended = new ArrayList<>(suspendedRunsById.values());
            for (DefaultAgentRun run : suspended) {
                runsById.remove(run.runId(), run);
            }
            suspendedRunsById.clear();
            lock.notifyAll();
        }
        try {
            if (manualCompactionCancellation != null) {
                manualCompactionCancellation.cancel(abortReason);
            }
            for (DefaultAgentRun run : suspended) {
                if (run != active) {
                    run.detachForShutdown();
                }
            }
            if (active != null) {
                active.abort(abortReason);
                awaitTerminalBounded(active, timeout);
            }
        } finally {
            synchronized (lock) {
                closed = true;
                closing = false;
                activeRun = null;
                lastRun = null;
                suspendedRunsById.clear();
                runsById.clear();
                operationKeysByRunId.clear();
                activeChildrenByParentRunId.clear();
                lock.notifyAll();
            }
            closeListener.accept(this);
        }
    }

    /** Waits for a terminal run only until the given deadline, logging a structured warning on timeout. */
    private void awaitTerminalBounded(DefaultAgentRun run, Duration timeout) {
        long timeoutNanos;
        try {
            timeoutNanos = timeout.toNanos();
        } catch (ArithmeticException error) {
            timeoutNanos = Long.MAX_VALUE;
        }
        try {
            run.result().toCompletableFuture().get(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            LOGGER.warn(
                    "Session {} close timed out after {} ms while run {} was still active; releasing resources",
                    sessionId(),
                    timeout.toMillis(),
                    run.runId());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            LOGGER.warn(
                    "Session {} close was interrupted while waiting for run {}; releasing resources",
                    sessionId(),
                    run.runId());
        } catch (ExecutionException | CancellationException error) {
            LOGGER.warn(
                    "Session {} close observed an abnormal run result for run {}: {}",
                    sessionId(),
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
        }
    }

    /** Returns the owning runtime for collaborators composing approval, loops, and sub-runs. */
    AgentRuntime runtime() {
        return runtime;
    }

    /**
     * Returns the session lifecycle monitor used to serialize suspension publication, claim
     * handoff, and abort coordination so durable state and in-memory state never diverge.
     */
    Object lifecycleLock() {
        return lock;
    }

    /**
     * Returns an explicit structured-output contract bound to a run via
     * {@link #restoreStructured(String, OutputContract)}, when present.
     *
     * <p>Approval recovery prefers this verified explicit contract over the runtime registry so a
     * caller-supplied matching contract can resume a suspended run even when the contract is not
     * registered in the current runtime.
     */
    Optional<OutputContract<?>> findExplicitContract(String runId) {
        Objects.requireNonNull(runId, "runId");
        synchronized (lock) {
            return Optional.ofNullable(explicitContractsByRunId.get(runId));
        }
    }

    /**
     * Resolves one structured-output contract with strict verification precedence:
     * verified live handle contract, verified explicit restored contract, then runtime registry.
     *
     * @param continuation frozen or checkpoint continuation carrying contract identity/fingerprint
     * @return verified contract, or null when the continuation is not structured
     */
    OutputContract<?> resolveContract(RunContinuation continuation) {
        Objects.requireNonNull(continuation, "continuation");
        String runId = continuation.runId();
        Optional<DefaultAgentRun> live = findLiveOrSuspendedRun(runId);
        if (live.isPresent()) {
            OutputContract<?> liveContract = live.get().outputContract();
            if (liveContract != null) {
                ensureContractMatches(liveContract, continuation, "Live run");
                return liveContract;
            }
        }
        Optional<OutputContract<?>> explicit = findExplicitContract(runId);
        if (explicit.isPresent()) {
            OutputContract<?> contract = explicit.get();
            ensureContractMatches(contract, continuation, "Explicit OutputContract");
            return contract;
        }
        return ApprovalRecovery.resolveAndVerifyContract(runtime, continuation).orElse(null);
    }

    /** Rejects a resolved contract whose identity or fingerprint diverges from the continuation. */
    private static void ensureContractMatches(
            OutputContract<?> contract, RunContinuation continuation, String label) {
        if (continuation.outputContractId() == null
                || !continuation.outputContractId().equals(contract.id())
                || !Objects.equals(
                        continuation.outputContractFingerprint(), contract.fingerprint())) {
            throw JaException.approvalConflict(
                    label + " '" + contract.id()
                            + "' does not match the frozen continuation contract");
        }
    }

    /**
     * Acquires post-tool recovery through one store-level ownership-and-checkpoint CAS.
     *
     * <p>No session metadata write precedes the ownership write: independent store instances race
     * on the same durable run row/log lock, and exactly one generation can win before its lease
     * expires. The winning token is read back from the same durable run record by the coordinator.
     */
    boolean tryClaimPostToolRecovery(String runId, RunContinuation continuation) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(continuation, "continuation");
        Instant now = runtime.clock().instant();
        Instant evaluationTime = now;
        RunOwnership current = store.findRun(key, runId)
                .map(StoredRun::executionOwnership)
                .orElse(null);
        if (current != null
                && current.leaseExpiresAt() != null
                && now.isBefore(current.leaseExpiresAt())
                && AgentRuntime.isInstanceClosed(current.executionOwner())) {
            // Explicitly closed owners are immediately recoverable, as they are for approval
            // batches. Evaluate at the old lease boundary and start the winner's new lease there;
            // this neither waits for the old deadline nor leaves the winner immediately expired.
            evaluationTime = current.leaseExpiresAt();
        }
        return store.claimPostToolRecovery(
                key,
                runId,
                runtime.instanceId(),
                evaluationTime,
                evaluationTime.plus(runtime.executingClaimLease()));
    }

    /**
     * Binds an explicit verified contract to a run for the lifetime of this session facade.
     *
     * <p>Called from {@code restoreStructuredLocked} after fingerprint verification so subsequent
     * approval claims resolve the exact caller-supplied contract first.
     */
    void bindExplicitContract(String runId, OutputContract<?> contract) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(contract, "contract");
        synchronized (lock) {
            explicitContractsByRunId.put(runId, contract);
        }
    }

    private static final String STRUCTURED_METADATA_PREFIX = "ja.structured.";

    /**
     * Persists structured-output accounting in session metadata without appending a SessionEntry,
     * preserving entry counts and tip/finalEntryId semantics while still surviving restart.
     */
    void persistStructuredAccounting(
            String runId,
            OutputStrategyMode effectiveStrategy,
            OutputStrategyMode strategyUsed,
            int correctionAttempts,
            boolean nativeFallbackUsed) {
        Objects.requireNonNull(runId, "runId");
        synchronized (lock) {
            try {
                SessionSnapshot snapshot = snapshot();
                Map<String, String> metadata = new LinkedHashMap<>(snapshot.metadata());
                String prefix = STRUCTURED_METADATA_PREFIX + runId + ".";
                if (effectiveStrategy != null) {
                    metadata.put(prefix + "effectiveStrategy", effectiveStrategy.name());
                }
                if (strategyUsed != null) {
                    metadata.put(prefix + "strategyUsed", strategyUsed.name());
                }
                metadata.put(prefix + "correctionAttempts", Integer.toString(correctionAttempts));
                metadata.put(prefix + "nativeFallbackUsed", Boolean.toString(nativeFallbackUsed));
                store.updateMetadata(key, snapshot.version(), snapshot.title(), metadata);
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed to persist structured accounting metadata for run {}: {}",
                        runId,
                        SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
            }
        }
    }

    /** Reads persisted structured accounting metadata for one run, or null when absent. */
    private StructuredAccounting findStructuredAccounting(String runId) {
        String prefix = STRUCTURED_METADATA_PREFIX + runId + ".";
        Map<String, String> metadata = snapshot().metadata();
        String attempts = metadata.get(prefix + "correctionAttempts");
        if (attempts == null) {
            return null;
        }
        OutputStrategyMode effectiveStrategy = parseStrategy(metadata.get(prefix + "effectiveStrategy"));
        OutputStrategyMode strategyUsed = parseStrategy(metadata.get(prefix + "strategyUsed"));
        int correctionAttempts;
        try {
            correctionAttempts = Integer.parseInt(attempts);
        } catch (NumberFormatException error) {
            correctionAttempts = 0;
        }
        boolean nativeFallbackUsed =
                Boolean.parseBoolean(metadata.get(prefix + "nativeFallbackUsed"));
        return new StructuredAccounting(
                effectiveStrategy, strategyUsed, correctionAttempts, nativeFallbackUsed);
    }

    /** Parses a persisted strategy mode without failing restoration on unknown legacy values. */
    private static OutputStrategyMode parseStrategy(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return OutputStrategyMode.valueOf(value);
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    /** Immutable structured accounting restored from session metadata. */
    private record StructuredAccounting(
            OutputStrategyMode effectiveStrategy,
            OutputStrategyMode strategyUsed,
            int correctionAttempts,
            boolean nativeFallbackUsed) {
    }

    /**
     * Finds a durable post-tool crash-recovery checkpoint for a run by scanning custom entries.
     *
     * <p>After {@code completeBatch} commits tool results, the loop persists a
     * {@code ja.run_post_tool_checkpoint} CUSTOM entry carrying the advanced continuation. When a
     * crash occurs before the next model turn, {@code resumeReady} uses this checkpoint to resume
     * directly at the next model turn without re-executing any tool.
     */
    Optional<RunContinuation> findPostToolCheckpoint(String runId) {
        Objects.requireNonNull(runId, "runId");
        List<SessionEntry> entries = store.loadEntries(key);
        for (int index = entries.size() - 1; index >= 0; index--) {
            try {
                Optional<RunContinuation> checkpoint = PostToolCheckpoint.read(
                        entries.get(index), runId, attachmentResolver());
                if (checkpoint.isPresent()) {
                    return checkpoint;
                }
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Ignoring malformed post-tool checkpoint for run {}: {}",
                        runId,
                        SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
            }
        }
        return Optional.empty();
    }

    /** Returns the durable session store. */
    SessionStore store() {
        return store;
    }

    /**
     * Pre-validates incoming message attachments against runtime limits and model capabilities
     * before any Base64 decode for persistence or any durable write happens.
     *
     * <p>Only messages that actually carry attachments trigger provider capability resolution so
     * plain text prompts keep their existing fast path.
     */
    private void validateIncomingMessages(List<Message> messages) {
        validateAndDecodeAttachments(messages);
    }

    /**
     * Validates attachments once and returns their decoded bytes for the immediate persistence encode.
     *
     * <p>The map is confined to one start/append call. No decoded attachment body is retained in a
     * session-field cache after the durable write, while the exact validated bytes and digest are
     * reused instead of being decoded a second time.
     */
    private Map<AttachmentContent, ValidatedAttachment> validateAndDecodeAttachments(
            List<Message> messages) {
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
        ModelRef model = runtime.model();
        ModelCapabilities capabilities = runtime.providerRegistry().resolve(model).capabilities(model);
        return runtime.attachmentPolicy().validateAndDecode(messages, capabilities);
    }

    /** Preflights historical attachment references before recovery materializes any bytes. */
    void preflightRecoveryAttachments(SessionTree tree) {
        Objects.requireNonNull(tree, "tree");
        ModelRef model = runtime.model();
        ModelCapabilities capabilities =
                runtime.providerRegistry().resolve(model).capabilities(model);
        preflightHistoricalAttachments(tree, capabilities);
    }

    /** Extracts content blocks from each sealed message variant; system messages carry none. */
    private static List<ContentBlock> contentBlocks(Message message) {
        return switch (message) {
            case io.github.kongweiguang.ja.ai.domain.model.SystemMessage ignored -> List.of();
            case UserMessage user -> user.content();
            case AssistantMessage assistant -> assistant.content();
            case io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage result -> result.content();
        };
    }

    /**
     * Preflights historical attachment references before materializing their bytes so an oversized
     * or over-budget request fails before loading every payload into memory.
     *
     * <p>Counts and declared byte sizes come from persisted references without decoding base64;
     * actual integrity (declared length and SHA-256) is still verified when each StoredAttachment
     * is constructed during materialization.
     */
    void preflightHistoricalAttachments(
            SessionTree tree, ModelCapabilities capabilities) {
        Objects.requireNonNull(tree, "tree");
        Objects.requireNonNull(capabilities, "capabilities");
        AttachmentLimits limits = runtime.attachmentLimits().intersect(capabilities.attachmentLimits());
        int totalCount = 0;
        long totalBytes = 0L;
        for (SessionEntry entry : new ContextProjection().effectiveHistory(tree).effectiveEntries()) {
            if (entry.type() != EntryType.MESSAGE) {
                continue;
            }
            List<AttachmentRef> references;
            try {
                references = MessageCodec.extractAttachmentRefs(entry.payload());
            } catch (RuntimeException error) {
                throw error;
            }
            int messageCount = 0;
            for (AttachmentRef reference : references) {
                if (!capabilities.supportsModality(reference.modality())) {
                    throw JaException.unsupportedMedia(
                            "Model capabilities do not support attachment modality "
                                    + reference.modality() + " for MIME type " + reference.mimeType());
                }
                if (!capabilities.supportsMimeType(reference.mimeType())) {
                    throw JaException.unsupportedMedia(
                            "Model capabilities do not support attachment MIME type "
                                    + reference.mimeType());
                }
                messageCount++;
                totalCount++;
                if (messageCount > limits.maxAttachmentsPerMessage()) {
                    throw JaException.attachmentTooLarge(
                            "Message exceeds the maximum attachment count of "
                                    + limits.maxAttachmentsPerMessage());
                }
                if (totalCount > limits.maxAttachmentsPerRequest()) {
                    throw JaException.attachmentTooLarge(
                            "Request exceeds the maximum attachment count of "
                                    + limits.maxAttachmentsPerRequest());
                }
                if (reference.sizeBytes() > limits.maxFileBytes()) {
                    throw JaException.attachmentTooLarge(
                            "Attachment '" + reference.attachmentId()
                                    + "' exceeds the maximum file size of "
                                    + limits.maxFileBytes() + " bytes");
                }
                totalBytes = addBytes(totalBytes, reference.sizeBytes(), limits.maxRequestBytes());
                if (totalBytes > limits.maxRequestBytes()) {
                    throw JaException.attachmentTooLarge(
                            "Request exceeds the maximum attachment budget of "
                                    + limits.maxRequestBytes() + " bytes");
                }
            }
        }
    }

    /** Adds declared attachment bytes with overflow protection. */
    private static long addBytes(long current, long delta, long limit) {
        if (delta < 0) {
            throw JaException.invalidAttachment("Attachment size cannot be negative");
        }
        try {
            return Math.addExact(current, delta);
        } catch (ArithmeticException error) {
            throw JaException.attachmentTooLarge("Attachment byte budget overflow");
        }
    }

    /**
     * Builds a resolver materializing persisted {@code type=attachment} references from the store
     * into fresh inline image or document content for provider requests and history reads.
     */
    AttachmentResolver attachmentResolver() {
        return reference -> {
            StoredAttachment stored = store.findAttachment(key, reference.attachmentId())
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
            };
        };
    }

    /**
     * Encodes messages as linear session entries starting after the supplied parent/version while
     * externalizing every attachment into its decoded bytes, SHA-256 reference, and stored payload.
     *
     * <p>Each attachment payload is decoded exactly once here; Base64 is never retained inside
     * session history entries, and attachment bytes and references commit with the entries.
     */
    EntryBatch encodeMessages(
            List<Message> messages, String startParentId, long startVersion, Instant timestamp) {
        return encodeMessages(messages, startParentId, startVersion, timestamp, Map.of());
    }

    /** Validates message attachments and encodes them with the reused decoded-byte cache. */
    EntryBatch encodeValidatedMessages(
            List<Message> messages, String startParentId, long startVersion, Instant timestamp) {
        Map<AttachmentContent, ValidatedAttachment> validatedBytes =
                validateAndDecodeAttachments(messages);
        return encodeMessages(
                messages, startParentId, startVersion, timestamp, validatedBytes);
    }

    /** Encodes messages reusing bytes already validated/decoded for the same attachment payload. */
    EntryBatch encodeMessages(
            List<Message> messages,
            String startParentId,
            long startVersion,
            Instant timestamp,
            Map<AttachmentContent, ValidatedAttachment> validatedBytes) {
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(timestamp, "timestamp");
        Objects.requireNonNull(validatedBytes, "validatedBytes");
        List<SessionEntry> entries = new ArrayList<>(messages.size());
        List<StoredAttachment> attachments = new ArrayList<>();
        AttachmentWriter writer = content -> {
            ValidatedAttachment validated = validatedBytes.get(content);
            byte[] bytes = validated != null
                    ? validated.decodedBytes()
                    : decodeBase64Once(content);
            String sha256 = validated != null ? validated.sha256Hex() : sha256Hex(bytes);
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
            Objects.requireNonNull(message, "message");
            revision++;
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

    /** Appends one atomic message batch for the active run, including attachment payloads. */
    void appendMessages(DefaultAgentRun run, List<Message> messages) {
        appendMessagesBatch(run, messages);
    }

    /**
     * Encodes and atomically appends one message batch for a run, returning the updated snapshot so
     * callers can chain persistence without re-reading the store.
     */
    SessionSnapshot appendMessagesBatch(DefaultAgentRun run, List<Message> messages) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(messages, "messages");
        if (messages.isEmpty()) {
            return snapshot();
        }
        synchronized (lock) {
            ensureNotClosedLocked();
            // P1-10: Validate tool-result/incoming attachments against policy before persisting
            // any durable history, and reuse the validated decoded bytes in the same encode pass.
            Map<AttachmentContent, ValidatedAttachment> validatedBytes =
                    validateAndDecodeAttachments(messages);
            SessionSnapshot snapshot = snapshot();
            EntryBatch batch = encodeMessages(
                    messages,
                    snapshot.tipEntryId(),
                    snapshot.version(),
                    runtime.clock().instant(),
                    validatedBytes);
            return store.appendBatchOwned(
                    key,
                    snapshot.version(),
                    snapshot.tipEntryId(),
                    batch,
                    run.runId(),
                    run.executionOwnership());
        }
    }

    /**
     * Executes automatic or overflow compaction for the active loop outside the lifecycle lock,
     * committing strictly against the captured snapshot and emitting its committed boundary.
     */
    CompactionResult compactForRun(
            DefaultAgentRun run,
            CompactionRequest request,
            long fixedRequestTokens,
            ContextUsage usage) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(usage, "usage");
        SessionTree tree = tree();
        SessionSnapshot expectedSnapshot = tree.snapshot();
        CompactionResult result = runtime.compactionStrategy().compact(
                tree,
                runtime.contextPolicy(),
                request,
                fixedRequestTokens,
                usage.effectiveInputTokens(),
                usage.source(),
                run.cancellation());
        if (result instanceof CompactionResult.Skipped skipped) {
            return skipped;
        }
        CompactionResult.Applied applied = (CompactionResult.Applied) result;
        run.cancellation().throwIfCancelled();
        String compactionEntryId = UUID.randomUUID().toString();
        synchronized (lock) {
            ensureNotClosedLocked();
            run.cancellation().throwIfCancelled();
            SessionEntry entry = SessionEntry.compaction(
                    compactionEntryId,
                    sessionId(),
                    expectedSnapshot.tipEntryId(),
                    expectedSnapshot.version() + 1L,
                    applied.payload(),
                    runtime.clock().instant());
            store.appendEntriesOwned(
                    key,
                    expectedSnapshot.version(),
                    expectedSnapshot.tipEntryId(),
                    List.of(entry),
                    run.runId(),
                    run.executionOwnership());
            contextManager.invalidateAnchor();
        }
        run.emit(new io.github.kongweiguang.ja.agent.domain.event.AgentEvent.ContextCompacted(
                sessionId(), run.runId(), applied.payload()));
        return new CompactionResult.Applied(
                compactionEntryId, applied.payload(), applied.trigger());
    }

    /** Returns the per-session context manager coordinating usage anchors and pruning. */
    ContextManager contextManager() {
        return contextManager;
    }

    /** Counts compaction boundary entries along the active path of the supplied tree. */
    int compactionCount(SessionTree tree) {
        Objects.requireNonNull(tree, "tree");
        return ContextManager.countCompactions(tree);
    }

    /** Returns the strictly inner-loop queue. */
    SteeringQueue steeringQueue() {
        return steeringQueue;
    }

    /** Returns the strictly outer-loop queue. */
    FollowUpQueue followUpQueue() {
        return followUpQueue;
    }

    /**
     * Records suspension for one run: releases the execution slot immediately, keeps the live
     * handle addressable by run id, and wakes idle waiters.
     */
    void onRunSuspended(DefaultAgentRun run) {
        Objects.requireNonNull(run, "run");
        synchronized (lock) {
            if (activeRun == run) {
                activeRun = null;
            }
            suspendedRunsById.put(run.runId(), run);
            runsById.put(run.runId(), run);
            if (run.operationKey() != null) {
                operationKeysByRunId.put(run.runId(), run.operationKey());
            }
            lastRun = run;
            lock.notifyAll();
        }
    }

    /**
     * Claims the exclusive execution slot for a suspended run before its resumed segment starts.
     *
     * @return {@code true} when the caller owns the slot, {@code false} while another run executes,
     *     the session is closing, or the run is not a known suspended/active handle
     */
    boolean claimExecutionSlot(DefaultAgentRun run) {
        Objects.requireNonNull(run, "run");
        synchronized (lock) {
            if (closing || closed) {
                return false;
            }
            if (activeRun != null && activeRun != run) {
                return false;
            }
            DefaultAgentRun suspended = suspendedRunsById.get(run.runId());
            if (suspended != run && activeRun != run) {
                return false;
            }
            suspendedRunsById.remove(run.runId());
            activeRun = run;
            lastRun = run;
            lock.notifyAll();
            return true;
        }
    }

    /** Releases the execution slot held by the run without cancelling its durable state. */
    void releaseExecutionSlot(DefaultAgentRun run) {
        Objects.requireNonNull(run, "run");
        synchronized (lock) {
            if (activeRun == run) {
                activeRun = null;
            }
            lock.notifyAll();
        }
    }

    /** Finds a live active or suspended run handle by run id. */
    Optional<DefaultAgentRun> findLiveOrSuspendedRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        synchronized (lock) {
            return Optional.ofNullable(liveOrSuspendedLocked(runId));
        }
    }

    /**
     * Evicts a stale local suspended handle for a run that is confirmed executing on a different
     * runtime instance.
     *
     * <p>Removes the handle from the suspended map ONLY when it is not actively executing locally
     * (i.e., it is not the current {@code activeRun}). This prevents a stale {@code WAITING_APPROVAL}
     * handle cached before a remote runtime claimed the batch from blocking subsequent local
     * session activity or being returned for duplicate decisions.
     *
     * @param runId run identity whose stale suspended handle should be evicted
     * @return {@code true} when a stale suspended handle was evicted
     */
    boolean evictStaleSuspendedRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        synchronized (lock) {
            DefaultAgentRun suspended = suspendedRunsById.get(runId);
            if (suspended == null) {
                return false;
            }
            // Never evict a handle that is actively executing locally.
            if (activeRun == suspended) {
                return false;
            }
            suspendedRunsById.remove(runId);
            // Also remove from the general run cache if it is the same non-terminal handle.
            AgentRun cached = runsById.get(runId);
            if (cached == suspended && !suspended.state().isTerminal()) {
                runsById.remove(runId);
            }
            lock.notifyAll();
            return true;
        }
    }

    /**
     * Returns the live suspended handle for one waiting run, creating it from a durable continuation
     * when the session facade was rebuilt after restart.
     */
    DefaultAgentRun getOrCreateSuspendedRun(
            String runId, OutputContract<?> contract, RunContinuation continuation) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(continuation, "continuation");
        synchronized (lock) {
            return getOrCreateSuspendedRunLocked(runId, contract, continuation);
        }
    }

    /** Returns the public operation key bound to a run when known. */
    Optional<String> operationKeyForRun(String runId) {
        Objects.requireNonNull(runId, "runId");
        synchronized (lock) {
            String mapped = operationKeysByRunId.get(runId);
            if (mapped != null) {
                return Optional.of(mapped);
            }
            DefaultAgentRun live = liveOrSuspendedLocked(runId);
            if (live != null && live.operationKey() != null) {
                return Optional.of(live.operationKey());
            }
            return Optional.empty();
        }
    }

    /**
     * Starts the live handle for an already admitted child aggregate without writing it a second time.
     *
     * <p>The store has already committed capacity validation, seed entries, initial task, run row,
     * operation binding, and ownership. This method only claims the local execution slot and starts
     * the loop from the exact prepared identities.
     */
    AgentRun startCommittedChildRun(
            ChildRunAdmission admission,
            UserMessage task,
            CancellationTokenSource linkedCancellation) {
        Objects.requireNonNull(admission, "admission");
        Objects.requireNonNull(task, "task");
        StoredRun initialRun = admission.initialRun();
        CancellationTokenSource cancellation =
                linkedCancellation == null ? new CancellationTokenSource() : linkedCancellation;
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNoActiveOrWaitingRunLocked();
            DefaultAgentRun run = runtime.loop().createRun(
                    this,
                    initialRun.runId(),
                    List.of(task),
                    cancellation,
                    null,
                    initialRun.firstEntryId(),
                    null,
                    initialRun.depth(),
                    initialRun.parentSessionId(),
                    initialRun.parentRunId(),
                    this::onRunTerminal);
            run.executionOwnership(Objects.requireNonNull(
                    initialRun.executionOwnership(), "child admission must include an ownership fence"));
            runsById.put(initialRun.runId(), run);
            activeRun = run;
            lastRun = run;
            run.start();
            return run;
        }
    }

    /**
     * Starts one child run through the same durable run-start path used by plain and structured
     * prompts while linking cancellation to the parent chain.
     */
    AgentRun startChildRun(
            UserMessage task,
            CancellationTokenSource linkedCancellation,
            int depth,
            SessionKey parentSessionKey,
            String parentRunId) {
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(parentSessionKey, "parentSessionKey");
        if (parentRunId == null || parentRunId.isBlank()) {
            throw JaException.invalidArgument("parentRunId cannot be blank");
        }
        CancellationTokenSource cancellation =
                linkedCancellation == null ? new CancellationTokenSource() : linkedCancellation;
        synchronized (lock) {
            ensureAvailableLocked();
            ensureNoActiveOrWaitingRunLocked();
            return startRunInternal(
                    task,
                    null,
                    null,
                    depth,
                    parentSessionKey.sessionId(),
                    parentRunId,
                    cancellation);
        }
    }

    /** Tracks one child handle under its parent run for cascade cancellation. */
    void registerChildHandle(String parentRunId, ChildRunHandle child) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        Objects.requireNonNull(child, "child");
        synchronized (lock) {
            List<ChildRunHandle> handles =
                    activeChildrenByParentRunId.computeIfAbsent(parentRunId, ignored -> new ArrayList<>());
            if (!handles.contains(child)) {
                handles.add(child);
            }
        }
    }

    /** Removes a terminal child handle from its parent run's active child set. */
    void unregisterChildHandle(String parentRunId, ChildRunHandle child) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        Objects.requireNonNull(child, "child");
        synchronized (lock) {
            List<ChildRunHandle> handles = activeChildrenByParentRunId.get(parentRunId);
            if (handles == null) {
                return;
            }
            handles.remove(child);
            if (handles.isEmpty()) {
                activeChildrenByParentRunId.remove(parentRunId);
            }
        }
    }

    /** Returns the active child handles currently registered under one parent run. */
    List<ChildRunHandle> activeChildren(String parentRunId) {
        Objects.requireNonNull(parentRunId, "parentRunId");
        synchronized (lock) {
            return activeChildrenLocked(parentRunId);
        }
    }

    /**
     * Releases slot/cache state when a run becomes terminal and atomically persists its terminal
     * durable run record with the final completion fact.
     */
    void onRunTerminal(DefaultAgentRun run) {
        AgentResult result = run.terminalResult();
        RunState terminalState;
        String cascadeReason;
        synchronized (lock) {
            try {
                Optional<StoredRun> existing = store.findRun(key, run.runId());
                if (existing.isEmpty()) {
                    throw new SessionConflictException(
                            sessionId(),
                            "Run id '" + run.runId() + "' does not exist for this session");
                }
                // AgentLoop already committed the terminal record on its success/failure path.
                // Only complete paths without a terminal durable record (e.g. waiting cancellation)
                // persist here, and persistence failures propagate instead of being swallowed.
                if (!existing.get().state().isTerminal()) {
                    persistTerminalLocked(run, result);
                }
            } finally {
                if (activeRun == run) {
                    activeRun = null;
                }
                suspendedRunsById.remove(run.runId());
                String operationKey = run.operationKey() != null
                        ? run.operationKey()
                        : operationKeysByRunId.get(run.runId());
                if (operationKey != null) {
                    operationKeysByRunId.putIfAbsent(run.runId(), operationKey);
                }
                runsById.put(run.runId(), run);
                evictOverflowTerminalRunsLocked();
                lock.notifyAll();
            }
            terminalState = run.state();
            cascadeReason = result != null && result.errorMessage() != null
                    ? result.errorMessage()
                    : "Parent run was cancelled";
        }
        if (terminalState == RunState.CANCELLED) {
            cascadeDurableChildrenQuietly(run.runId(), cascadeReason);
        }
    }

    /** Persists one exact terminal StoredRun record through the atomic finishRun transaction. */
    private void persistTerminalLocked(DefaultAgentRun run, AgentResult result) {
        Optional<StoredRun> existingOpt = store.findRun(key, run.runId());
        if (existingOpt.isEmpty()) {
            throw new SessionConflictException(
                    sessionId(),
                    "Run id '" + run.runId() + "' does not exist for this session");
        }
        StoredRun existing = existingOpt.get();
        RunState terminalState = result != null ? result.state() : run.state();
        if (!terminalState.isTerminal()) {
            terminalState = RunState.FAILED;
        }
        String finalEntryId = resolveFinalEntryId(existing, result);
        OutputContract<?> contract = run.outputContract();
        String contractId = existing.outputContractId() != null
                ? existing.outputContractId()
                : contract == null ? null : contract.id();
        String contractFingerprint = existing.outputContractFingerprint() != null
                ? existing.outputContractFingerprint()
                : contract == null ? null : contract.fingerprint();
        String parentSessionId = existing.parentSessionId() != null
                ? existing.parentSessionId()
                : run.parentSessionId();
        String parentRunId = existing.parentRunId() != null
                ? existing.parentRunId()
                : run.parentRunId();
        Instant now = runtime.clock().instant();
        StoredRun terminalRun = new StoredRun(
                key,
                run.runId(),
                terminalState,
                existing.version() + 1L,
                existing.firstEntryId() != null ? existing.firstEntryId() : run.firstEntryId(),
                finalEntryId,
                result != null ? result.turns() : existing.turns(),
                result != null ? result.totalUsage() : existing.totalUsage(),
                result != null ? result.duration() : existing.activeDuration(),
                contractId,
                contractFingerprint,
                parentSessionId,
                parentRunId,
                existing.depth(),
                existing.errorCode(),
                result != null ? result.errorMessage() : existing.errorMessage(),
                existing.createdAt(),
                now,
                now);
        SessionSnapshot snapshot = snapshot();
        String operationKey = run.operationKey() != null
                ? run.operationKey()
                : operationKeysByRunId.get(run.runId());
        String storeOperationKey =
                operationKey != null ? operationKey : syntheticOperationKey(run.runId());
        store.finishRunOwned(
                key,
                snapshot.version(),
                snapshot.tipEntryId(),
                EntryBatch.of(List.of()),
                terminalRun,
                storeOperationKey,
                run.executionOwnership());
    }

    /** Resolves the final assistant entry owned by a run without loading attachment payloads. */
    private String resolveFinalEntryId(StoredRun existing, AgentResult result) {
        if (result == null || result.finalMessage() == null) {
            return existing.finalEntryId();
        }
        String firstEntryId = existing.firstEntryId();
        boolean started = firstEntryId == null;
        String lastAssistantId = existing.finalEntryId();
        for (SessionEntry entry : store.loadEntries(key)) {
            if (!started) {
                if (entry.id().equals(firstEntryId)) {
                    started = true;
                } else {
                    continue;
                }
            }
            if (entry.type() == EntryType.MESSAGE && isAssistantPayload(entry)) {
                lastAssistantId = entry.id();
            }
        }
        return lastAssistantId;
    }

    /** Returns whether one message entry carries an assistant payload without decoding bodies. */
    private static boolean isAssistantPayload(SessionEntry entry) {
        return entry.payload() instanceof JsonObject object
                && object.get("type") instanceof JsonString type
                && "assistant".equals(type.value());
    }

    /** Restores a plain or structured operation result without re-executing recorded work. */
    private AgentRun existingRunForOperationLocked(String runId, String operationKey) {
        DefaultAgentRun live = liveOrSuspendedLocked(runId);
        if (live != null) {
            return live;
        }
        AgentRun cached = runsById.get(runId);
        if (cached != null) {
            return cached;
        }
        Optional<StoredRun> storedOpt = store.findRun(key, runId);
        if (storedOpt.isPresent()) {
            StoredRun stored = storedOpt.get();
            if (stored.state() == RunState.WAITING_APPROVAL) {
                Optional<StoredApprovalBatch> openBatch = store.findOpenBatch(key)
                        .filter(batch -> runId.equals(batch.batch().continuation().runId()));
                if (openBatch.isPresent()) {
                    OutputContract<?> contract = resolveRegisteredContract(stored);
                    return getOrCreateSuspendedRunLocked(
                            runId, contract, openBatch.get().batch().continuation());
                }
            }
            // P1-04: An idempotent operation retry after a crash between completeBatch and the next
            // model turn can resume from committed tool results instead of reporting unknown outcome.
            if (stored.state() == RunState.RUNNING && findPostToolCheckpoint(runId).isPresent()) {
                return runtime.approvalCoordinator().resumeReady(this, runId);
            }
            if (!stored.state().isTerminal()) {
                return RestoredAgentRun.unknownOutcome(
                        this,
                        runId,
                        "Run state after restart is not terminal: " + stored.state());
            }
            return new RestoredAgentRun(this, stored);
        }
        boolean completed = operationKey != null
                && store.findRunIdByOperationKey(key, OperationKeys.completedKey(operationKey))
                        .map(runId::equals)
                        .orElse(false);
        return new RestoredAgentRun(this, runId, completed);
    }

    /**
     * Resolves a stored contract only when it is registered with the exact persisted fingerprint,
     * never loading classes from durable strings.
     */
    private OutputContract<?> resolveRegisteredContract(StoredRun stored) {
        if (stored.outputContractId() == null) {
            return null;
        }
        return runtime.findOutputContract(stored.outputContractId())
                .filter(contract -> contract.fingerprint().equals(stored.outputContractFingerprint()))
                .orElse(null);
    }

    /** Restores a structured handle from live suspended/active state or a durable terminal record. */
    private <T> StructuredAgentRun<T> restoreStructuredLocked(
            String runId, OutputContract<T> contract) {
        DefaultAgentRun live = liveOrSuspendedLocked(runId);
        if (live != null) {
            verifyLiveContract(live, contract);
            bindExplicitContract(runId, contract);
            return DefaultStructuredAgentRun.wrap(live, contract);
        }
        StoredRun stored = store.findRun(key, runId)
                .orElseThrow(() -> JaException.invalidArgument("Unknown run: " + runId));
        verifyStoredContract(stored, contract);
        bindExplicitContract(runId, contract);
        if (stored.state() == RunState.WAITING_APPROVAL) {
            StoredApprovalBatch openBatch = store.findOpenBatch(key)
                    .filter(batch -> runId.equals(batch.batch().continuation().runId()))
                    .orElseThrow(() -> JaException.approvalConflict(
                            "Run '" + runId + "' is waiting for approval without an open batch"));
            DefaultAgentRun suspended = getOrCreateSuspendedRunLocked(
                    runId, contract, openBatch.batch().continuation());
            return DefaultStructuredAgentRun.wrap(suspended, contract);
        }
        if (stored.state() == RunState.RUNNING && !stored.state().isTerminal()) {
            // P1-09: A nonterminal RUNNING run with a committed post-tool checkpoint is recoverable
            // and may bind an explicit contract before scheduling its resumed segment.
            AgentRun resumed;
            try {
                resumed = runtime.approvalCoordinator().resumeReady(this, runId);
            } catch (RuntimeException error) {
                throw JaException.approvalConflict(
                        "Run '" + runId + "' is not recoverable in state RUNNING: "
                                + SensitiveDataSanitizer.sanitizeDiagnostic(
                                        extractMessage(error), 256));
            }
            if (resumed instanceof DefaultAgentRun defaultRun) {
                return DefaultStructuredAgentRun.wrap(defaultRun, contract);
            }
            throw JaException.approvalConflict(
                    "Run '" + runId + "' could not be restored as a live recoverable structured run");
        }
        if (!stored.state().isTerminal()) {
            throw JaException.approvalConflict(
                    "Run '" + runId + "' is not terminal or suspended in state " + stored.state());
        }
        return restoredStructuredFromStored(stored, contract);
    }

    /** Builds a non-executing structured restored handle from a terminal durable run record. */
    private <T> StructuredAgentRun<T> restoredStructuredFromStored(
            StoredRun stored, OutputContract<T> contract) {
        RestoredAgentRun delegate = new RestoredAgentRun(this, stored);
        AgentResult agentResult = delegate.result().toCompletableFuture().join();
        StructuredAccounting persisted = findStructuredAccounting(stored.runId());
        RunContinuation checkpoint =
                persisted == null ? findLatestCheckpointContinuation(stored.runId()) : null;
        int correctionAttempts = persisted != null
                ? persisted.correctionAttempts()
                : checkpoint == null ? 0 : checkpoint.correctionAttempts();
        OutputStrategyMode effectiveStrategy = persisted != null
                ? persisted.effectiveStrategy()
                : checkpoint == null ? null : checkpoint.effectiveStrategy();
        if (effectiveStrategy == null
                && persisted != null
                && persisted.nativeFallbackUsed()) {
            effectiveStrategy = OutputStrategyMode.TOOL_FALLBACK;
        }
        OutputStrategyMode recordedStrategyUsed =
                persisted == null ? null : persisted.strategyUsed();
        if (stored.state() == RunState.COMPLETED) {
            String rawJson = finalAssistantJson(stored);
            ValidationOutcome<T> outcome = structuredOutputValidator.validate(contract, rawJson);
            if (!(outcome instanceof ValidationOutcome.Valid<?> valid)) {
                throw JaException.outputValidationFailed(
                        "Stored structured run '" + stored.runId()
                                + "' failed strict validation: " + violationSummary(outcome));
            }
            @SuppressWarnings("unchecked")
            T restoredValue = (T) valid.value();
            OutputStrategyMode strategyUsed = recordedStrategyUsed != null
                    ? recordedStrategyUsed
                    : effectiveStrategy != null
                            ? effectiveStrategy
                            : (contract.strategy() == OutputStrategyMode.AUTO
                                    ? OutputStrategyMode.NATIVE_JSON_SCHEMA
                                    : contract.strategy());
            StructuredResult<T> structuredResult =
                    new StructuredResult<>(agentResult, restoredValue, correctionAttempts, strategyUsed);
            return DefaultStructuredAgentRun.restored(delegate, contract, structuredResult);
        }
        if (stored.state() == RunState.FAILED || stored.state() == RunState.CANCELLED) {
            OutputStrategyMode strategyUsed = recordedStrategyUsed != null
                    ? recordedStrategyUsed
                    : effectiveStrategy;
            StructuredResult<T> structuredResult =
                    new StructuredResult<>(agentResult, null, correctionAttempts, strategyUsed);
            return DefaultStructuredAgentRun.restored(delegate, contract, structuredResult);
        }
        throw JaException.approvalConflict(
                "Run '" + stored.runId() + "' cannot restore structured result from state "
                        + stored.state());
    }

    /** Finds the latest persisted continuation checkpoint for accounting/metadata restoration. */
    private RunContinuation findLatestCheckpointContinuation(String runId) {
        List<SessionEntry> entries = store.loadEntries(key);
        for (int index = entries.size() - 1; index >= 0; index--) {
            SessionEntry entry = entries.get(index);
            if (entry.type() != EntryType.CUSTOM) {
                continue;
            }
            if (!(entry.payload() instanceof JsonObject object)) {
                continue;
            }
            try {
                Optional<RunContinuation> checkpoint = PostToolCheckpoint.read(
                        entry, runId, attachmentResolver());
                if (checkpoint.isPresent()) {
                    return checkpoint.get();
                }
            } catch (RuntimeException ignored) {
                // Ignore malformed checkpoints and keep scanning older entries.
            }
        }
        return null;
    }

    /** Reads the persisted canonical final assistant JSON for one completed structured run. */
    private String finalAssistantJson(StoredRun stored) {
        List<SessionEntry> entries = store.loadEntries(key);
        SessionEntry target = null;
        SessionEntry lastAssistant = null;
        boolean started = stored.firstEntryId() == null;
        for (SessionEntry entry : entries) {
            if (!started) {
                if (entry.id().equals(stored.firstEntryId())) {
                    started = true;
                } else {
                    continue;
                }
            }
            if (entry.type() == EntryType.MESSAGE && isAssistantPayload(entry)) {
                lastAssistant = entry;
                if (entry.id().equals(stored.finalEntryId())) {
                    target = entry;
                }
            }
        }
        if (target == null && stored.finalEntryId() != null) {
            for (SessionEntry entry : entries) {
                if (entry.id().equals(stored.finalEntryId()) && isAssistantPayload(entry)) {
                    target = entry;
                    break;
                }
            }
        }
        if (target == null) {
            target = lastAssistant;
        }
        if (target == null) {
            throw JaException.outputValidationFailed(
                    "Stored structured run '" + stored.runId()
                            + "' has no final assistant message to restore");
        }
        Message decoded = MessageCodec.fromJson(target.payload(), attachmentResolver());
        if (decoded instanceof AssistantMessage assistant) {
            return assistant.text();
        }
        throw JaException.outputValidationFailed(
                "Stored structured run '" + stored.runId()
                        + "' final entry is not an assistant message");
    }

    /** Formats one bounded safe validation violation for restored failure diagnostics. */
    private static String violationSummary(ValidationOutcome<?> outcome) {
        if (outcome instanceof ValidationOutcome.Invalid<?> invalid) {
            List<OutputViolation> violations = invalid.violations();
            if (!violations.isEmpty()) {
                OutputViolation first = violations.getFirst();
                return first.path() + " " + first.code() + ": " + first.message();
            }
        }
        return "validation failed";
    }

    /** Verifies a live run was created for the exact contract shape being restored. */
    private static void verifyLiveContract(DefaultAgentRun run, OutputContract<?> contract) {
        OutputContract<?> existing = run.outputContract();
        if (existing == null
                || !existing.id().equals(contract.id())
                || !existing.fingerprint().equals(contract.fingerprint())) {
            throw JaException.approvalConflict(
                    "OutputContract mismatch for run '" + run.runId() + "' and contract '"
                            + contract.id() + "'");
        }
    }

    /** Verifies durable contract identity and fingerprint before restoring a structured run. */
    private static void verifyStoredContract(StoredRun stored, OutputContract<?> contract) {
        if (stored.outputContractId() == null
                || stored.outputContractFingerprint() == null
                || !stored.outputContractId().equals(contract.id())
                || !stored.outputContractFingerprint().equals(contract.fingerprint())) {
            throw JaException.approvalConflict(
                    "OutputContract mismatch for stored run '" + stored.runId() + "' and contract '"
                            + contract.id() + "'");
        }
    }

    /**
     * Unified durable run-start path shared by plain prompts, structured prompts, and child runs.
     *
     * <p>The initial user message (with durable attachment references), operation binding, and
     * accepted StoredRun commit atomically through {@link SessionStore#startRun}. The caller must
     * hold {@link #lock} and have verified the execution slot and waiting-approval constraints.
     */
    private <T> AgentRun startRunInternal(
            UserMessage message,
            String operationKey,
            OutputContract<T> contract,
            int depth,
            String parentSessionId,
            String parentRunId,
            CancellationTokenSource cancellation) {
        String proposedRunId = UUID.randomUUID().toString();
        Instant now = runtime.clock().instant();
        // P1-10: Reject invalid or oversized attachments before any Base64 decode for persistence
        // and before store.startRun persists anything.
        SessionSnapshot snapshot = snapshot();
        Map<AttachmentContent, ValidatedAttachment> validatedBytes =
                validateAndDecodeAttachments(List.of(message));
        EntryBatch initialBatch = encodeMessages(
                List.of(message),
                snapshot.tipEntryId(),
                snapshot.version(),
                now,
                validatedBytes);
        String firstEntryId = initialBatch.entries().getFirst().id();
        StoredRun initialRun = new StoredRun(
                key,
                proposedRunId,
                RunState.ACCEPTED,
                0L,
                firstEntryId,
                null,
                0,
                Usage.ZERO,
                Duration.ZERO,
                contract == null ? null : contract.id(),
                contract == null ? null : contract.fingerprint(),
                parentSessionId,
                parentRunId,
                depth,
                null,
                null,
                now,
                now,
                null);
        String storeOperationKey =
                operationKey != null ? operationKey : syntheticOperationKey(proposedRunId);
        SessionStore.OperationAppendResult appended = store.startRunOwned(
                key,
                snapshot.version(),
                snapshot.tipEntryId(),
                initialBatch,
                initialRun,
                storeOperationKey,
                runtime.instanceId(),
                now.plus(runtime.executingClaimLease()));
        if (appended.existingOperation()) {
            if (contract != null) {
                return restoreStructuredLocked(appended.runId(), contract);
            }
            return existingRunForOperationLocked(appended.runId(), operationKey);
        }
        String runId = appended.runId();
        if (contract != null) {
            // P1-09: Live structured runs immediately bind their verified contract so recovery uses
            // the exact same resolution precedence as explicitly restored runs.
            bindExplicitContract(runId, contract);
        }
        CancellationTokenSource effectiveCancellation =
                cancellation == null ? new CancellationTokenSource() : cancellation;
        DefaultAgentRun run = runtime.loop().createRun(
                this,
                runId,
                List.of(message),
                effectiveCancellation,
                contract,
                firstEntryId,
                operationKey,
                depth,
                parentSessionId,
                parentRunId,
                this::onRunTerminal);
        run.executionOwnership(Objects.requireNonNull(
                appended.executionOwnership(), "startRunOwned must return a fencing token"));
        runsById.put(runId, run);
        if (operationKey != null) {
            operationKeysByRunId.put(runId, operationKey);
        }
        activeRun = run;
        lastRun = run;
        run.start();
        if (contract != null) {
            return DefaultStructuredAgentRun.wrap(run, contract);
        }
        return run;
    }

    /** Returns the live active or suspended handle matching a run id, if any. */
    private DefaultAgentRun liveOrSuspendedLocked(String runId) {
        if (activeRun != null && activeRun.runId().equals(runId)) {
            return activeRun;
        }
        DefaultAgentRun suspended = suspendedRunsById.get(runId);
        if (suspended != null) {
            return suspended;
        }
        AgentRun cached = runsById.get(runId);
        if (cached instanceof DefaultAgentRun cachedRun && !cachedRun.state().isTerminal()) {
            return cachedRun;
        }
        return null;
    }

    /** Creates or returns a suspended handle for one waiting run while rejecting a busy slot. */
    private DefaultAgentRun getOrCreateSuspendedRunLocked(
            String runId, OutputContract<?> contract, RunContinuation continuation) {
        DefaultAgentRun existing = liveOrSuspendedLocked(runId);
        if (existing != null) {
            return existing;
        }
        if (closed || closing) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
        if (activeRun != null && !activeRun.runId().equals(runId)) {
            throw new SessionBusyException(sessionId());
        }
        DefaultAgentRun suspended = runtime.loop().createSuspendedRun(
                this, runId, contract, continuation, this::onRunTerminal);
        suspendedRunsById.put(runId, suspended);
        runsById.put(runId, suspended);
        if (continuation.operationKey() != null) {
            operationKeysByRunId.put(runId, continuation.operationKey());
        }
        lastRun = suspended;
        lock.notifyAll();
        return suspended;
    }

    /** Evicts least-recently-used terminal runs beyond the fixed bound while preserving active and suspended runs. */
    private void evictOverflowTerminalRunsLocked() {
        int terminalCount = 0;
        for (AgentRun cached : runsById.values()) {
            if (isEvictableTerminalRunLocked(cached)) {
                terminalCount++;
            }
        }
        if (terminalCount <= MAX_CACHED_TERMINAL_RUNS) {
            return;
        }
        Iterator<Map.Entry<String, AgentRun>> iterator = runsById.entrySet().iterator();
        while (terminalCount > MAX_CACHED_TERMINAL_RUNS && iterator.hasNext()) {
            Map.Entry<String, AgentRun> entry = iterator.next();
            if (!isEvictableTerminalRunLocked(entry.getValue())) {
                continue;
            }
            iterator.remove();
            operationKeysByRunId.remove(entry.getKey());
            terminalCount--;
        }
    }

    /** Active, suspended, and non-terminal runs stay pinned until terminal bookkeeping releases them. */
    private boolean isEvictableTerminalRunLocked(AgentRun cached) {
        if (cached == activeRun) {
            return false;
        }
        if (cached instanceof DefaultAgentRun run && suspendedRunsById.get(run.runId()) == run) {
            return false;
        }
        return cached.state().isTerminal();
    }

    /** Rejects new public work while closing or closed. */
    private void ensureAvailableLocked() {
        if (closing || closed) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
    }

    /** Allows an active run to close tool pairs while session closure is waiting for it. */
    private void ensureNotClosedLocked() {
        if (closed) {
            throw JaException.invalidArgument("Session is closed: " + sessionId());
        }
    }

    /** Rejects work while an approval checkpoint owns the session's history-write boundary. */
    private void ensureNotWaitingApprovalLocked() {
        if (!suspendedRunsById.isEmpty() || store.findOpenBatch(key).isPresent()) {
            throw new SessionBusyException(sessionId());
        }
    }

    /** Rejects overlapping new runs and branch/compaction while a run, manual compact, or wait is active. */
    private void ensureNoActiveOrWaitingRunLocked() {
        if (activeRun != null || manualCompacting) {
            throw new SessionBusyException(sessionId());
        }
        ensureNotWaitingApprovalLocked();
    }

    /** Verifies no active run or approval wait raced ahead while the current call owns manual compact. */
    private void ensureNoActiveOrWaitingRunDuringManualCompactLocked() {
        if (activeRun != null) {
            throw new SessionBusyException(sessionId());
        }
        ensureNotWaitingApprovalLocked();
    }

    /** Snapshots active children under one parent run while the caller holds {@link #lock}. */
    private List<ChildRunHandle> activeChildrenLocked(String parentRunId) {
        List<ChildRunHandle> handles = activeChildrenByParentRunId.get(parentRunId);
        return handles == null ? List.of() : List.copyOf(handles);
    }

    /** Aborts cascade children without letting one failing child block parent cancellation. */
    private static void abortChildrenQuietly(List<ChildRunHandle> children, String reason) {
        for (ChildRunHandle child : children) {
            try {
                child.abort(reason);
            } catch (RuntimeException error) {
                LOGGER.warn(
                        "Failed to cascade abort to child session {}: {}",
                        child.sessionKey().sessionId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(extractMessage(error), 256));
            }
        }
    }

    /** Decodes one attachment payload once with strict standard Base64 semantics. */
    private static byte[] decodeBase64Once(AttachmentContent content) {
        try {
            return Base64.getDecoder().decode(content.base64Data());
        } catch (IllegalArgumentException error) {
            throw JaException.invalidAttachment(
                    "Attachment base64Data is not valid strict base64");
        }
    }

    /** Computes the lowercase SHA-256 hex digest of one decoded attachment payload. */
    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException error) {
            throw JaException.internalError("SHA-256 is unavailable", error);
        }
    }

    /** Builds the deterministic private store operation key for a run without a public key. */
    private static String syntheticOperationKey(String runId) {
        return SYNTHETIC_OPERATION_PREFIX + runId;
    }

    /** Extracts a safe exception message for warning logs without dumping raw arguments. */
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

    /** Rejects invalid operation keys while preserving null as "no idempotency key" for this facade. */
    private static String normalizeOperationKey(String operationKey) {
        if (operationKey == null) {
            return null;
        }
        return OperationKeys.requireValidOperationKey(operationKey);
    }

    /** Reads a nullable string field from a JSON object without throwing on absent keys. */
    private static String stringField(JsonObject object, String name) {
        JsonValue value = object.get(name);
        return value instanceof JsonString string ? string.value() : null;
    }
}
