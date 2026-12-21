/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.json.JsonString;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ContentBlock;
import io.github.kongweiguang.ja.ai.domain.model.Message;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.ToolResultMessage;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalBatchView;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalDecision;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalStatus;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.ApprovalView;
import io.github.kongweiguang.ja.agent.domain.approval.FrozenToolCall;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.output.OutputContract;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.ApprovalClaim;
import io.github.kongweiguang.ja.agent.domain.session.DecisionWriteResult;
import io.github.kongweiguang.ja.agent.domain.session.EntryBatch;
import io.github.kongweiguang.ja.agent.domain.session.RunOwnership;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.session.SessionSnapshot;
import io.github.kongweiguang.ja.agent.domain.session.SessionStore;
import io.github.kongweiguang.ja.agent.domain.session.StoredApprovalBatch;
import io.github.kongweiguang.ja.agent.domain.session.StoredRun;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates durable approval suspension, single-decision CAS writes, exclusive batch claims,
 * expiration, waiting abort, and unknown-outcome blocking.
 *
 * @author kongweiguang
 */
final class ApprovalCoordinator {
    private static final Logger LOGGER = LoggerFactory.getLogger(ApprovalCoordinator.class);
    private static final int MAX_ABORT_RETRIES = 16;
    private static final int MAX_RESULT_CHARS = 4_096;
    private static final String SYSTEM_EXPIRY_DECIDED_BY = "system:expiry";
    private static final String EXPIRY_REASON = "Approval timed out";
    /** Parses {@code claim:<ownerId>:<uuid>[:<epochMillis>]} claim identities for ownership recovery. */
    private static final Pattern CLAIM_ID_PATTERN = Pattern.compile(
            "^claim:(?<owner>[^:]+):(?<uuid>[0-9a-fA-F-]{36})(?::(?<epoch>\\d+))?$");

    private final AgentRuntime runtime;
    /** Claims currently being handed off to a live handle in this process, protected from orphan detection. */
    private final Set<String> inFlightClaims = ConcurrentHashMap.newKeySet();

    /** Creates one coordinator bound to the immutable runtime composition. */
    ApprovalCoordinator(AgentRuntime runtime) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
    }

    /**
     * Returns the safe pending approval view, lazily expiring due pending requests first without
     * allowing a concurrent race to break the read-only projection.
     *
     * @param session owning session facade
     * @return safe approval batch view when waiting or ready, otherwise empty
     */
    Optional<ApprovalBatchView> pendingApprovals(AgentSession session) {
        Objects.requireNonNull(session, "session");
        SessionStore store = session.store();
        Instant now = runtime.clock().instant();
        Optional<StoredApprovalBatch> open = store.findOpenBatch(session.key());
        if (open.isEmpty()) {
            return Optional.empty();
        }
        StoredApprovalBatch stored = open.get();
        if (stored.state() == ApprovalBatchStatus.WAITING && hasExpiredPending(stored, now)) {
            try {
                expireApprovals(session, now);
            } catch (RuntimeException race) {
                // A concurrent decision, claim, or cancel may win; the view is rebuilt from durable state.
            }
            open = store.findOpenBatch(session.key());
            if (open.isEmpty()) {
                return Optional.empty();
            }
            stored = open.get();
        }
        if (stored.state() == ApprovalBatchStatus.WAITING
                || stored.state() == ApprovalBatchStatus.READY) {
            return Optional.of(toView(stored, now));
        }
        return Optional.empty();
    }

    /**
     * Atomically commits the assistant message together with the frozen suspended batch, then marks
     * the run suspended and emits the committed approval and suspension events.
     *
     * @param run owning run handle
     * @param prepared frozen preflight plan requiring approval
     * @param assistantMessage assistant message containing the original tool calls
     * @param continuation immutable continuation checkpoint
     */
    void suspend(
            DefaultAgentRun run,
            PreparedToolBatch prepared,
            AssistantMessage assistantMessage,
            RunContinuation continuation) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(prepared, "prepared");
        Objects.requireNonNull(assistantMessage, "assistantMessage");
        Objects.requireNonNull(continuation, "continuation");
        AgentSession session = run.session();
        // Serialize the durable suspension publication with the in-memory state transition so a
        // fast concurrent approval can never claim the batch while the run still reads RUNNING.
        synchronized (session.lifecycleLock()) {
            // P1-04: Stop the active segment heartbeat BEFORE committing suspendBatch. Otherwise a
            // concurrent heartbeat tick could observe the post-suspension WAITING_APPROVAL state,
            // receive false from renewRunExecutionLease, and wrongly cancel the legitimately
            // suspended run.
            run.stopSegmentHeartbeat();
            // P1-03: Abort may have won while preflight was running; recheck cancellation inside
            // the lifecycle lock immediately before committing suspension and abort instead.
            if (run.cancellation().isCancelled()
                    || run.state() == RunState.CANCEL_REQUESTED) {
                throw JaException.cancelled(
                        run.cancellation().reason() == null || run.cancellation().reason().isBlank()
                                ? "Operation aborted"
                                : run.cancellation().reason());
            }
            SessionSnapshot snapshot = session.snapshot();
            Instant now = runtime.clock().instant();
            String assistantEntryId = UUID.randomUUID().toString();
            long committedVersion = snapshot.version() + 1L;
            SessionEntry assistantEntry = SessionEntry.message(
                    assistantEntryId,
                    session.sessionId(),
                    snapshot.tipEntryId(),
                    committedVersion,
                    assistantMessage,
                    now);
            SuspendedToolBatch suspended = prepared.toSuspendedBatch(
                    session.key(),
                    assistantEntryId,
                    committedVersion,
                    assistantEntryId,
                    continuation,
                    now);
            session.store().suspendBatchOwned(
                    session.key(),
                    snapshot.version(),
                    snapshot.tipEntryId(),
                    assistantEntry,
                    suspended,
                    run.executionOwnership());
            run.markSuspended();
            List<ApprovalView> pendingViews = suspended.approvals().stream()
                    .map(request -> new ApprovalView(request, ApprovalStatus.PENDING, null))
                    .toList();
            ApprovalBatchView batchView = new ApprovalBatchView(
                    suspended.batchId(),
                    suspended.continuation().runId(),
                    0L,
                    suspended.expectedSessionVersion(),
                    pendingViews,
                    now);
            run.emit(new AgentEvent.ApprovalRequested(session.sessionId(), run.runId(), batchView));
            run.emit(new AgentEvent.RunSuspended(
                    session.sessionId(),
                    run.runId(),
                    suspended.batchId(),
                    continuation.turnIndex()));
        }
    }

    /**
     * Records one human approval decision and either resumes the ready batch or returns the waiting
     * handle without starting any execution thread.
     *
     * @param session owning session facade
     * @param submission validated human decision
     * @param decidedBy authenticated business identity
     * @return waiting or resumed run handle
     */
    AgentRun submit(AgentSession session, ApprovalSubmission submission, String decidedBy) {
        Objects.requireNonNull(session, "session");
        // Serialize claim/handoff with durable suspension publication on the same session monitor
        // so a fast approval can never claim a batch while the run still reads RUNNING.
        synchronized (session.lifecycleLock()) {
            return submitLocked(session, submission, decidedBy);
        }
    }

    private AgentRun submitLocked(
            AgentSession session, ApprovalSubmission submission, String decidedBy) {
        if (submission == null) {
            throw JaException.invalidArgument("Approval submission is required");
        }
        submission.validateUserDecision();
        if (decidedBy == null || decidedBy.isBlank()) {
            throw JaException.invalidArgument("decidedBy cannot be blank");
        }
        SessionStore store = session.store();
        SessionKey key = session.key();
        Instant now = runtime.clock().instant();
        Optional<StoredApprovalBatch> open = store.findOpenBatch(key);
        if (open.isPresent()) {
            StoredApprovalBatch stored = open.get();
            if (stored.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN
                    || (stored.state() == ApprovalBatchStatus.EXECUTING
                            && isOrphanedExecuting(session, stored, now))) {
                ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
            }
            if (stored.state() == ApprovalBatchStatus.EXECUTING) {
                String ownerId = parseClaimOwnerId(stored.claimId());
                if (ownerId != null && !ownerId.equals(runtime.instanceId())) {
                    // P2: An identical retry from this submission is idempotent even after a remote
                    // runtime claimed the batch; only a genuinely new/conflicting decision rejects.
                    if (decisionAlreadyRecorded(stored, submission.approvalId(), submission.decision())) {
                        return remoteExecutingHandle(session, stored);
                    }
                    throw JaException.approvalConflict(
                            "Approval batch '" + stored.batch().batchId()
                                    + "' is currently executing on another runtime instance");
                }
            }
        }
        DecisionWriteResult writeResult = store.recordDecision(key, submission, decidedBy, now);
        ApprovalBatchView batchView = writeResult.batch();
        String runId = batchView.runId();
        if (!writeResult.duplicate()) {
            ApprovalView resolved = findApproval(batchView, submission.approvalId());
            if (resolved != null) {
                Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
                if (live.isPresent()) {
                    live.get().emit(new AgentEvent.ApprovalResolved(
                            session.sessionId(), runId, resolved, batchView.batchVersion()));
                }
            }
        }
        if (writeResult.ready()) {
            return tryClaimAndResume(session, batchView.batchId(), runId);
        }
        Optional<StoredApprovalBatch> refreshed = store.findOpenBatch(key);
        if (refreshed.isEmpty()
                || !refreshed.get().batch().batchId().equals(batchView.batchId())) {
            return liveOrRestored(session, runId);
        }
        StoredApprovalBatch current = refreshed.get();
        if (current.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN
                || (current.state() == ApprovalBatchStatus.EXECUTING
                        && isOrphanedExecuting(session, current, now))) {
            ApprovalRecovery.verifyNotOrphanedExecuting(store, key, current, now);
        }
        if (current.state() == ApprovalBatchStatus.READY) {
            return tryClaimAndResume(session, current.batch().batchId(), runId);
        }
        if (current.state() == ApprovalBatchStatus.EXECUTING) {
            // A different live runtime owns this executing batch; never mutate its state.
            String ownerId = parseClaimOwnerId(current.claimId());
            if (ownerId != null && !ownerId.equals(runtime.instanceId())) {
                if (writeResult.duplicate()
                        || decisionAlreadyRecorded(
                                current, submission.approvalId(), submission.decision())) {
                    return remoteExecutingHandle(session, current);
                }
                throw JaException.approvalConflict(
                        "Approval batch '" + current.batch().batchId()
                                + "' is currently executing on another runtime instance");
            }
            return liveOrRestored(session, runId);
        }
        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
        if (live.isPresent()) {
            return live.get();
        }
        RunContinuation continuation = current.batch().continuation();
        OutputContract<?> contract = session.resolveContract(continuation);
        return session.getOrCreateSuspendedRun(runId, contract, continuation);
    }

    /** Returns whether a stored approval view already froze the identical human decision. */
    private static boolean decisionAlreadyRecorded(
            StoredApprovalBatch stored, String approvalId, ApprovalDecision decision) {
        for (ApprovalView view : stored.approvals()) {
            if (view.request().approvalId().equals(approvalId)) {
                return view.resolution() != null
                        && view.resolution().decision() == decision;
            }
        }
        return false;
    }

    /**
     * Returns a lightweight non-owning remote-status handle for a duplicate decision owned by a
     * remote runtime.
     *
     * <p>This performs no store mutation, claim, recovery CAS, or outcome-unknown transition.
     * When the batch is confirmed executing on a DIFFERENT runtime instance, any stale local
     * {@code WAITING_APPROVAL} handle is evicted from the session cache and a non-owning
     * {@link RestoredAgentRun#remoteActive} handle is returned — never the stale local handle.
     * The returned handle reflects the durable live status without holding local session slots,
     * so subsequent local session activity is never blocked once the remote run finishes.
     */
    private AgentRun remoteExecutingHandle(AgentSession session, StoredApprovalBatch stored) {
        String runId = stored.batch().continuation().runId();
        String ownerId = parseClaimOwnerId(stored.claimId());
        boolean confirmedRemote = ownerId != null && !ownerId.equals(runtime.instanceId());
        if (confirmedRemote) {
            // P2: The batch is confirmed executing on a different runtime instance. Evict any
            // stale local WAITING_APPROVAL handle so it cannot be returned or block local
            // session activity, then return a non-owning remote-status handle.
            session.evictStaleSuspendedRun(runId);
        } else {
            // Owner is this runtime or unknown: prefer a live local handle when one exists.
            Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
            if (live.isPresent()) {
                return live.get();
            }
        }
        // Return a non-owning remote-status handle backed by durable state. Never create or
        // cache a local WAITING_APPROVAL handle for a remotely EXECUTING run.
        Optional<StoredRun> storedRun = session.store().findRun(session.key(), runId);
        if (storedRun.isPresent()) {
            return RestoredAgentRun.remoteActive(session, storedRun.get());
        }
        // Fallback: no durable run record; reflect the batch's continuation run id as RUNNING.
        return RestoredAgentRun.remoteActive(
                session,
                new StoredRun(
                        session.key(),
                        runId,
                        RunState.RUNNING,
                        0L,
                        null,
                        null,
                        stored.batch().continuation().turnIndex(),
                        stored.batch().continuation().totalUsage(),
                        stored.batch().continuation().activeDuration(),
                        null,
                        null,
                        null,
                        null,
                        0,
                        null,
                        null,
                        Instant.now(),
                        Instant.now(),
                        null));
    }

    /**
     * Resumes a run whose batch is already ready, or returns its non-executing handle when it is
     * still waiting; terminal persisted runs are restored exactly.
     *
     * @param session owning session facade
     * @param runId run identity to resume
     * @return waiting, resumed, or restored terminal run handle
     */
    AgentRun resumeReady(AgentSession session, String runId) {
        Objects.requireNonNull(session, "session");
        synchronized (session.lifecycleLock()) {
            return resumeReadyLocked(session, runId);
        }
    }

    private AgentRun resumeReadyLocked(AgentSession session, String runId) {
        if (runId == null || runId.isBlank()) {
            throw JaException.invalidArgument("runId cannot be blank");
        }
        SessionStore store = session.store();
        SessionKey key = session.key();
        Instant now = runtime.clock().instant();
        Optional<StoredApprovalBatch> open = store.findOpenBatch(key);
        if (open.isPresent() && open.get().batch().continuation().runId().equals(runId)) {
            StoredApprovalBatch stored = open.get();
            if (stored.state() == ApprovalBatchStatus.WAITING && hasExpiredPending(stored, now)) {
                Optional<AgentRun> expired = expireApprovals(session, now);
                if (expired.isPresent()) {
                    return expired.get();
                }
                Optional<StoredApprovalBatch> refreshed = store.findOpenBatch(key);
                if (refreshed.isEmpty()
                        || !refreshed.get().batch().continuation().runId().equals(runId)) {
                    return restoredOrInvalid(session, runId);
                }
                stored = refreshed.get();
            }
            if (stored.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN) {
                ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
            } else if (stored.state() == ApprovalBatchStatus.EXECUTING) {
                if (isOrphanedExecuting(session, stored, now)) {
                    ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
                }
                String ownerId = parseClaimOwnerId(stored.claimId());
                if (ownerId != null && !ownerId.equals(runtime.instanceId())) {
                    throw JaException.approvalConflict(
                            "Approval batch '" + stored.batch().batchId()
                                    + "' is currently executing on another runtime instance");
                }
                return liveOrRestored(session, runId);
            } else if (stored.state() == ApprovalBatchStatus.WAITING) {
                Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
                if (live.isPresent()) {
                    return live.get();
                }
                RunContinuation continuation = stored.batch().continuation();
                OutputContract<?> contract = session.resolveContract(continuation);
                return session.getOrCreateSuspendedRun(runId, contract, continuation);
            } else if (stored.state() == ApprovalBatchStatus.READY) {
                return tryClaimAndResume(session, stored.batch().batchId(), runId);
            }
        }
        // P1-04: No open batch exists. Check whether the run crashed after committing tool results
        // but before the next model turn; if so, resume directly at the next model turn.
        Optional<AgentRun> postToolRecovery = tryResumeFromCommittedToolResults(session, runId, now);
        if (postToolRecovery.isPresent()) {
            return postToolRecovery.get();
        }
        return restoredOrInvalid(session, runId);
    }

    /**
     * Attempts post-tool crash recovery: when no open batch exists and the durable run is still
     * {@code RUNNING} with no live local handle, look for a {@code COMPLETED} batch whose tool
     * results were already committed, then resume the loop at the next model turn without
     * re-executing any tool.
     *
     * <p>This closes the crash window between {@code completeBatch} committing tool results and the
     * next model turn or terminal {@code finishRun} persisting.
     */
    private Optional<AgentRun> tryResumeFromCommittedToolResults(
            AgentSession session, String runId, Instant now) {
        SessionStore store = session.store();
        SessionKey key = session.key();
        Optional<StoredRun> storedRun = store.findRun(key, runId);
        if (storedRun.isEmpty() || storedRun.get().state() != RunState.RUNNING) {
            return Optional.empty();
        }
        // A live local handle owns this run; normal paths handle it.
        if (session.findLiveOrSuspendedRun(runId).isPresent()) {
            return Optional.empty();
        }
        if (session.activeRun().isPresent()) {
            return Optional.empty();
        }
        // Atomic completion always writes the exact advanced checkpoint with the tool results.
        // Never reconstruct a lossy zero-correction continuation when that marker is absent.
        Optional<RunContinuation> checkpoint = session.findPostToolCheckpoint(runId);
        if (checkpoint.isEmpty()) {
            return Optional.empty();
        }
        RunContinuation continuation = checkpoint.get();
        // P1-04: Exclusive durable CAS recovery ownership ensures two runtimes racing on the same
        // committed post-tool checkpoint produce exactly one winner and zero duplicate replay.
        if (!session.tryClaimPostToolRecovery(runId, continuation)) {
            // Another runtime won the durable recovery CAS; return an explicit non-executing
            // unknown-outcome handle instead of scheduling a duplicate model/tool replay.
            return Optional.of(RestoredAgentRun.unknownOutcome(
                    session,
                    runId,
                    "Post-tool recovery ownership was acquired by another runtime instance"));
        }
        RunOwnership ownership = store.findRun(key, runId)
                .orElseThrow()
                .executionOwnership();
        if (ownership == null || !ownership.executionOwner().equals(runtime.instanceId())) {
            return Optional.of(RestoredAgentRun.unknownOutcome(
                    session,
                    runId,
                    "Post-tool recovery ownership changed before the winning runtime read its fence"));
        }
        OutputContract<?> contract = session.resolveContract(continuation);
        DefaultAgentRun run = session.getOrCreateSuspendedRun(runId, contract, continuation);
        run.executionOwnership(ownership);
        if (!session.claimExecutionSlot(run)) {
            return Optional.empty();
        }
        run.schedulePostToolResume(continuation);
        return Optional.of(run);
    }

    /**
     * Expires every due pending approval in the session's waiting batch, emitting resolution events
     * and resuming the batch when the last decision makes it ready.
     *
     * @param session owning session facade
     * @param now trusted server evaluation time
     * @return resumed run when the batch became ready and was claimed, otherwise empty
     */
    Optional<AgentRun> expireApprovals(AgentSession session, Instant now) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(now, "now");
        synchronized (session.lifecycleLock()) {
            return expireApprovalsLocked(session, now);
        }
    }

    private Optional<AgentRun> expireApprovalsLocked(AgentSession session, Instant now) {
        SessionStore store = session.store();
        SessionKey key = session.key();
        Optional<StoredApprovalBatch> open = store.findOpenBatch(key);
        if (open.isEmpty() || open.get().state() != ApprovalBatchStatus.WAITING) {
            return Optional.empty();
        }
        StoredApprovalBatch batch = open.get();
        List<ApprovalView> due = batch.approvals().stream()
                .filter(view -> view.status() == ApprovalStatus.PENDING
                        && !now.isBefore(view.request().expiresAt()))
                .toList();
        if (due.isEmpty()) {
            return Optional.empty();
        }
        String runId = batch.batch().continuation().runId();
        long expectedSessionVersion = batch.batch().expectedSessionVersion();
        for (ApprovalView view : due) {
            String approvalId = view.request().approvalId();
            try {
                DecisionWriteResult result = store.recordDecision(
                        key,
                        new ApprovalSubmission(
                                approvalId,
                                expectedSessionVersion,
                                ApprovalDecision.EXPIRED,
                                EXPIRY_REASON),
                        SYSTEM_EXPIRY_DECIDED_BY,
                        now);
                if (!result.duplicate()) {
                    ApprovalView resolved = findApproval(result.batch(), approvalId);
                    if (resolved != null) {
                        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
                        if (live.isPresent()) {
                            live.get().emit(new AgentEvent.ApprovalResolved(
                                    session.sessionId(),
                                    runId,
                                    resolved,
                                    result.batch().batchVersion()));
                        }
                    }
                }
            } catch (JaException race) {
                if (race.errorCode() != JaErrorCode.APPROVAL_CONFLICT
                        && race.errorCode() != JaErrorCode.APPROVAL_EXPIRED) {
                    throw race;
                }
                // Another caller decided or cancelled this approval concurrently; continue the rest.
            }
        }
        Optional<StoredApprovalBatch> refreshed = store.findOpenBatch(key);
        if (refreshed.isPresent() && refreshed.get().state() == ApprovalBatchStatus.READY) {
            StoredApprovalBatch ready = refreshed.get();
            return Optional.of(tryClaimAndResume(
                    session,
                    ready.batch().batchId(),
                    ready.batch().continuation().runId()));
        }
        return Optional.empty();
    }

    /**
     * Atomically encodes and commits the frozen batch's original-order tool results under the
     * exclusive execution claim.
     *
     * @param run owning resumed run handle
     * @param claim winning execution claim
     * @param toolResults original-order tool result messages
     * @return committed session snapshot
     */
    SessionSnapshot completeBatch(
            DefaultAgentRun run,
            ApprovalClaim claim,
            List<ToolResultMessage> toolResults,
            RunContinuation postToolContinuation) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(toolResults, "toolResults");
        AgentSession session = run.session();
        SuspendedToolBatch batch = claim.batch();
        Instant now = runtime.clock().instant();
        List<Message> messages = List.<Message>copyOf(toolResults);
        // P1-10: Tool-result attachments must pass AttachmentPolicy before durable completion.
        EntryBatch entryBatch = session.encodeValidatedMessages(
                messages,
                batch.expectedTipEntryId(),
                batch.expectedSessionVersion(),
                now);
        return session.store()
                .completeBatch(session.key(), claim, entryBatch, postToolContinuation);
    }

    /**
     * Cancels a waiting or ready batch, closes every frozen call with an unexecuted cancellation
     * result in original call order, and completes any cached suspended handle as cancelled.
     *
     * @param session owning session facade
     * @param reason cancellation reason supplied by the caller
     */
    void abortWaiting(AgentSession session, String reason) {
        Objects.requireNonNull(session, "session");
        synchronized (session.lifecycleLock()) {
            abortWaitingLocked(session, reason);
        }
    }

    private void abortWaitingLocked(AgentSession session, String reason) {
        String reasonText = reason == null || reason.isBlank() ? "Cancelled" : reason.trim();
        SessionStore store = session.store();
        SessionKey key = session.key();
        Instant now = runtime.clock().instant();
        int attempts = 0;
        while (true) {
            Optional<StoredApprovalBatch> open = store.findOpenBatch(key);
            if (open.isEmpty()) {
                return;
            }
            StoredApprovalBatch stored = open.get();
            if (stored.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN) {
                ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
            }
            if (stored.state() != ApprovalBatchStatus.WAITING
                    && stored.state() != ApprovalBatchStatus.READY) {
                return;
            }
            List<ToolResultMessage> cancellations =
                    cancellationMessages(stored.batch(), reasonText, now);
            EntryBatch entryBatch = session.encodeValidatedMessages(
                    List.<Message>copyOf(cancellations),
                    stored.batch().expectedTipEntryId(),
                    stored.batch().expectedSessionVersion(),
                    now);
            try {
                store.cancelWaitingBatch(
                        key,
                        stored.batch().batchId(),
                        stored.batchVersion(),
                        entryBatch.entries(),
                        now);
                completeCancelledHandle(session, stored, reasonText);
                session.cascadeDurableChildrenQuietly(
                        stored.batch().continuation().runId(), reasonText);
                return;
            } catch (JaException conflict) {
                if (conflict.errorCode() != JaErrorCode.APPROVAL_CONFLICT) {
                    throw conflict;
                }
                attempts++;
                if (attempts >= MAX_ABORT_RETRIES) {
                    throw conflict;
                }
            }
        }
    }

    /**
     * Marks the claimed batch as having an unknown side-effect outcome through the durable store.
     *
     * @param session owning session facade
     * @param claim execution claim whose confirmation was lost
     */
    void markOutcomeUnknown(AgentSession session, ApprovalClaim claim) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(claim, "claim");
        session.store().markBatchOutcomeUnknown(
                session.key(),
                claim.batchId(),
                claim.claimId(),
                runtime.clock().instant());
    }

    /** Attempts the single exclusive claim and schedules the resumed execution segment. */
    private AgentRun tryClaimAndResume(AgentSession session, String batchId, String runId) {
        SessionStore store = session.store();
        SessionKey key = session.key();
        Instant now = runtime.clock().instant();
        StoredApprovalBatch stored = store.findBatch(key, batchId)
                .orElseThrow(() -> JaException.approvalConflict(
                        "Approval batch '" + batchId + "' is not registered in this session"));
        if (stored.state() == ApprovalBatchStatus.OUTCOME_UNKNOWN) {
            ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
        }
        if (stored.state() == ApprovalBatchStatus.EXECUTING) {
            if (isOrphanedExecuting(session, stored, now)) {
                ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
            }
            // Another live runtime owns this executing batch; never mutate its state.
            String ownerId = parseClaimOwnerId(stored.claimId());
            if (ownerId != null && !ownerId.equals(runtime.instanceId())) {
                throw JaException.approvalConflict(
                        "Approval batch '" + batchId
                                + "' is currently executing on another runtime instance");
            }
            return liveOrRestored(session, runId);
        }
        if (stored.state() != ApprovalBatchStatus.READY) {
            throw JaException.approvalConflict(
                    "Approval batch '" + batchId + "' is not ready for execution (state "
                            + stored.state() + ")");
        }
        RunContinuation continuation = stored.batch().continuation();
        if (parentCancelled(session, continuation)) {
            abortWaiting(session, "Parent run was cancelled");
            return liveOrRestored(session, runId);
        }
        // Validate frozen route/contract BEFORE claiming execution so invalid recovery never
        // transitions a READY batch into EXECUTING without a verified continuation.
        ApprovalRecovery.verifyRouteFingerprint(runtime, continuation);
        OutputContract<?> contract = session.resolveContract(continuation);
        String claimId = newClaimId(now);
        inFlightClaims.add(claimId);
        try {
            Optional<ApprovalClaim> claimed =
                    store.claimReadyBatch(key, batchId, stored.batchVersion(), claimId, now);
            if (claimed.isEmpty()) {
                return liveOrRestored(session, runId);
            }
            ApprovalClaim claim = claimed.get();
            renewLeaseQuietly(session, claim);
            DefaultAgentRun run = session.getOrCreateSuspendedRun(runId, contract, continuation);
            if (claim.executionOwnership() != null) {
                run.executionOwnership(claim.executionOwnership());
            }
            if (!session.claimExecutionSlot(run)) {
                reconcileAbandonedClaim(session, claim, "Session execution slot was busy");
                throw JaException.runOutcomeUnknown(
                        "Tool batch " + batchId
                                + " was claimed but the session execution slot is busy; automatic replay is blocked");
            }
            if (!run.scheduleResume(claim)) {
                if (run.cancellation().isCancelled()
                        || run.state() == RunState.CANCEL_REQUESTED
                        || run.state() == RunState.CANCELLED) {
                    reconcileCancelledClaim(
                            session, claim, "Operation aborted before claimed execution");
                } else {
                    reconcileAbandonedClaim(
                            session, claim, "Run handle could not schedule the claimed batch");
                }
                throw JaException.runOutcomeUnknown(
                        "Tool batch " + batchId
                                + " was claimed but could not be scheduled on the run handle; automatic replay is blocked");
            }
            return run;
        } finally {
            inFlightClaims.remove(claimId);
        }
    }

    /**
     * Renews the executing batch lease periodically until closed so a legitimate execution longer
     * than the initial lease is never marked OUTCOME_UNKNOWN by another runtime.
     */
    AutoCloseable startLeaseRenewal(AgentSession session, ApprovalClaim claim) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(claim, "claim");
        Duration lease = runtime.executingClaimLease();
        renewLeaseQuietly(session, claim);
        AtomicBoolean running = new AtomicBoolean(true);
        long intervalMillis = Math.max(1L, Math.min(1_000L, Math.max(1L, lease.toMillis() / 3L)));
        Thread heartbeat = Thread.ofVirtual()
                .name("ja-claim-lease-" + claim.batchId())
                .start(() -> {
                    while (running.get()) {
                        try {
                            Thread.sleep(intervalMillis);
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        if (!running.get()) {
                            return;
                        }
                        renewLeaseQuietly(session, claim);
                    }
                });
        return () -> {
            if (running.compareAndSet(true, false)) {
                heartbeat.interrupt();
            }
        };
    }

    /**
     * Starts ONE run-segment lease heartbeat covering the ENTIRE active execution segment.
     *
     * <p>Unlike {@link #startLeaseRenewal} which protects only approval-tool execution, this
     * heartbeat renews the run's durable execution lease (and any active EXECUTING batch claim
     * lease) periodically at {@code lease / 3} throughout the whole segment — including tool
     * execution AND all subsequent model calls — stopping cleanly when the returned handle is
     * closed in the outer {@code finally} block.
     *
     * <p>This prevents a second runtime from taking over a legitimately long-running post-tool
     * model turn whose lease would otherwise expire mid-segment.
     *
     * @param session owning session facade
     * @param run active run handle whose execution lease is renewed
     * @param activeClaim optional currently-executing approval claim whose lease is also renewed
     * @return closeable handle stopping the heartbeat
     */
    AutoCloseable startRunSegmentLeaseRenewal(
            AgentSession session, DefaultAgentRun run, ApprovalClaim activeClaim) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(run, "run");
        Duration lease = runtime.executingClaimLease();
        AtomicBoolean running = new AtomicBoolean(true);
        long intervalMillis = Math.max(1L, Math.min(1_000L, Math.max(1L, lease.toMillis() / 3L)));
        // Initial renewal so the lease is fresh at segment entry. If the renewal is rejected
        // (fenced out by a newer generation), cancel the local run immediately rather than
        // continuing a segment whose ownership was already lost.
        if (!renewRunLeaseQuietly(session, run) && !run.state().isTerminal()) {
            LOGGER.warn(
                    "Run {} lost execution ownership at segment start; requesting cancellation",
                    run.runId());
            running.set(false);
            run.requestCancellationOnly("Execution ownership lost at segment start");
            return () -> {};
        }
        if (activeClaim != null) {
            renewLeaseQuietly(session, activeClaim);
        }
        Thread heartbeat = Thread.ofVirtual()
                .name("ja-run-segment-lease-" + run.runId())
                .start(() -> {
                    while (running.get()) {
                        try {
                            Thread.sleep(intervalMillis);
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        if (!running.get()) {
                            return;
                        }
                        // P1-04: If the renewal is rejected, synchronize with the session
                        // lifecycle lock and check whether the run legitimately transitioned to
                        // WAITING_APPROVAL (suspension) or a terminal state before concluding
                        // ownership was lost. Only cancel when ownership was genuinely lost
                        // while the run is still RUNNING.
                        if (!renewRunLeaseQuietly(session, run)) {
                            synchronized (session.lifecycleLock()) {
                                if (!running.get()) {
                                    return;
                                }
                                RunState localState = run.state();
                                if (localState.isTerminal()
                                        || localState == RunState.WAITING_APPROVAL) {
                                    // Legitimate suspension or termination: stop renewing without
                                    // cancelling. The suspend path stops the heartbeat under the
                                    // same lock before committing, so this is a benign race.
                                    running.set(false);
                                    return;
                                }
                                // Check durable state too: the run may have been suspended by a
                                // concurrent path that already committed WAITING_APPROVAL.
                                Optional<StoredRun> durable = session.store()
                                        .findRun(session.key(), run.runId());
                                if (durable.isPresent()
                                        && (durable.get().state().isTerminal()
                                                || durable.get().state()
                                                        == RunState.WAITING_APPROVAL)) {
                                    running.set(false);
                                    return;
                                }
                                // Ownership was genuinely lost while RUNNING: stop renewing and
                                // request cancellation so the fenced-out segment never continues
                                // silently.
                                LOGGER.warn(
                                        "Run {} lost execution ownership mid-segment; requesting cancellation",
                                        run.runId());
                                running.set(false);
                                run.requestCancellationOnly(
                                        "Execution ownership lost mid-segment");
                                return;
                            }
                        }
                        if (activeClaim != null) {
                            renewLeaseQuietly(session, activeClaim);
                        }
                    }
                });
        AtomicReference<AutoCloseable> handleRef = new AtomicReference<>();
        AutoCloseable handle = () -> {
            if (running.compareAndSet(true, false)) {
                heartbeat.interrupt();
            }
            // Clear the run's reference only when it still points to this handle, preventing a
            // stale close from clearing a newer segment's heartbeat.
            run.clearSegmentHeartbeat(handleRef.get());
        };
        handleRef.set(handle);
        // Register the handle on the run so the suspend path can stop it before committing
        // the durable WAITING_APPROVAL transition.
        run.segmentHeartbeat(handle);
        return handle;
    }

    /**
     * Renews one run's execution lease while isolating transient store failures.
     *
     * @return {@code true} when the lease was renewed or the run has no ownership token,
     *     {@code false} when the store rejected the renewal (ownership lost)
     */
    private boolean renewRunLeaseQuietly(AgentSession session, DefaultAgentRun run) {
        try {
            RunOwnership ownership = run.executionOwnership();
            if (ownership == null) {
                return true;
            }
            return session.store().renewRunExecutionLease(
                    session.key(),
                    run.runId(),
                    ownership.executionOwner(),
                    ownership.executionGeneration(),
                    runtime.clock().instant().plus(runtime.executingClaimLease()));
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to renew run execution lease for run {}: {}",
                    run.runId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            // Transient store failure: treat as renewal success so the heartbeat keeps trying;
            // a persistent ownership loss will surface as a clean false return on the next tick.
            return true;
        }
    }

    /** Renews one claim lease while isolating transient store failures from the heartbeat loop. */
    private void renewLeaseQuietly(AgentSession session, ApprovalClaim claim) {
        try {
            session.store().renewBatchClaimLease(
                    session.key(),
                    claim.batchId(),
                    claim.claimId(),
                    runtime.clock().instant().plus(runtime.executingClaimLease()));
        } catch (RuntimeException error) {
            LOGGER.debug(
                    "Failed to renew executing lease for batch {}: {}",
                    claim.batchId(),
                    SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
        }
    }

    /**
     * Explicitly reconciles a claim whose execution could not be scheduled because cancellation won;
     * closes the batch durably with error results instead of silently abandoning the claim.
     */
    void reconcileAbandonedClaim(AgentSession session, ApprovalClaim claim, String reason) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(claim, "claim");
        SessionStore store = session.store();
        StoredApprovalBatch stored = store.findBatch(session.key(), claim.batchId()).orElse(null);
        if (stored == null
                || stored.state() != ApprovalBatchStatus.EXECUTING
                || !Objects.equals(stored.claimId(), claim.claimId())) {
            return;
        }
        Instant now = runtime.clock().instant();
        String safeReason = reason == null || reason.isBlank()
                ? "Cancelled before execution"
                : SensitiveDataSanitizer.sanitizeDiagnostic(reason, 1_024);
        List<ToolResultMessage> cancellations =
                cancellationMessages(claim.batch(), safeReason, now);
        EntryBatch entryBatch = session.encodeValidatedMessages(
                List.<Message>copyOf(cancellations),
                claim.batch().expectedTipEntryId(),
                claim.batch().expectedSessionVersion(),
                now);
        try {
            store.completeBatch(session.key(), claim, entryBatch);
        } catch (RuntimeException error) {
            // If completion lost a race or persisted state already moved, fall back to a durable
            // OUTCOME_UNKNOWN mark so the claim is never left silently abandoned.
            try {
                markOutcomeUnknown(session, claim);
            } catch (RuntimeException ignored) {
                LOGGER.warn(
                        "Failed to reconcile or mark abandoned claim for batch {}: {}",
                        claim.batchId(),
                        SensitiveDataSanitizer.sanitizeDiagnostic(safeMessage(error), 256));
            }
        }
    }

    /**
     * Reconciles a claim won by cancellation by closing its batch durably and completing the
     * cancelled handle so no acquired claim remains abandoned or unfinished.
     */
    void reconcileCancelledClaim(AgentSession session, ApprovalClaim claim, String reason) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(claim, "claim");
        String safeReason = reason == null || reason.isBlank() ? "Cancelled" : reason;
        reconcileAbandonedClaim(session, claim, safeReason);
        String runId = claim.batch().continuation().runId();
        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
        if (live.isEmpty() || live.get().state().isTerminal()) {
            return;
        }
        DefaultAgentRun run = live.get();
        RunContinuation continuation = claim.batch().continuation();
        String sanitizedReason = SensitiveDataSanitizer.sanitizeDiagnostic(safeReason, 1_024);
        AgentResult result = new AgentResult(
                session.sessionId(),
                runId,
                RunState.CANCELLED,
                null,
                List.of(),
                continuation.totalUsage(),
                continuation.turnIndex(),
                continuation.activeDuration(),
                sanitizedReason);
        AgentEvent.RunFailed terminalEvent = new AgentEvent.RunFailed(
                session.sessionId(),
                runId,
                JaException.cancelled(sanitizedReason),
                RunState.CANCELLED);
        run.completeCancelledFromWaiting(result, terminalEvent);
    }

    /** Logs one safe diagnostic message. */
    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /** Returns whether an executing batch has no live non-terminal owner in this process. */
    private boolean isOrphanedExecuting(AgentSession session, StoredApprovalBatch stored) {
        return isOrphanedExecuting(session, stored, runtime.clock().instant());
    }

    /**
     * Determines whether an executing batch is orphaned by parsing the owner identity embedded in
     * the claim id and applying the cross-instance ownership protocol.
     *
     * <p>Claim ids produced by this runtime use {@code claim:<ownerId>:<uuid>:<epochMillis>}. Legacy
     * or synthetic claims without that shape fall back to the original process-local check so
     * direct-store crash tests keep their semantics. A claim owned by another live runtime in this
     * JVM is never orphaned; a claim owned by a confirmed-closed runtime is orphaned immediately;
     * an unknown remote owner is orphaned only after the configured executing-claim lease elapses.
     */
    private boolean isOrphanedExecuting(AgentSession session, StoredApprovalBatch stored, Instant now) {
        if (stored.state() != ApprovalBatchStatus.EXECUTING) {
            return false;
        }
        String claimId = stored.claimId();
        if (claimId != null && inFlightClaims.contains(claimId)) {
            return false;
        }
        String ownerId = parseClaimOwnerId(claimId);
        if (ownerId == null) {
            // Legacy / synthetic store claim: preserve the original process-local orphan check.
            return isLocallyOrphaned(session, stored);
        }
        if (ownerId.equals(runtime.instanceId())) {
            return isLocallyOrphaned(session, stored);
        }
        if (AgentRuntime.isInstanceOpen(ownerId)) {
            // Another live runtime in this JVM owns the claim; never mark it unknown.
            return false;
        }
        if (AgentRuntime.isInstanceClosed(ownerId)) {
            // The owner explicitly closed; its executing work cannot still be progressing here.
            return true;
        }
        // Remote JVM or unknown process: honor the lease embedded in the claim id timestamp.
        Instant leaseExpiresAt = session.store()
                .findBatchClaimLeaseExpiresAt(session.key(), stored.batch().batchId())
                .orElse(null);
        if (leaseExpiresAt != null) {
            return !now.isBefore(leaseExpiresAt);
        }
        Instant claimedAt = parseClaimEpochMillis(claimId);
        if (claimedAt == null) {
            return false;
        }
        return !now.isBefore(claimedAt.plus(runtime.executingClaimLease()));
    }

    /** Applies the original process-local orphan check for claims owned by this runtime or legacy ids. */
    private boolean isLocallyOrphaned(AgentSession session, StoredApprovalBatch stored) {
        String runId = stored.batch().continuation().runId();
        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
        if (live.isPresent() && !live.get().state().isTerminal()) {
            return false;
        }
        Optional<AgentRun> active = session.activeRun();
        return active.isEmpty()
                || !active.get().runId().equals(runId)
                || active.get().state().isTerminal();
    }

    /** Extracts the owner instance id from a structured claim id, or null for legacy formats. */
    private static String parseClaimOwnerId(String claimId) {
        if (claimId == null) {
            return null;
        }
        Matcher matcher = CLAIM_ID_PATTERN.matcher(claimId);
        return matcher.matches() ? matcher.group("owner") : null;
    }

    /** Extracts the claim timestamp from a structured claim id, or null when absent or malformed. */
    private static Instant parseClaimEpochMillis(String claimId) {
        if (claimId == null) {
            return null;
        }
        Matcher matcher = CLAIM_ID_PATTERN.matcher(claimId);
        if (!matcher.matches() || matcher.group("epoch") == null) {
            return null;
        }
        try {
            return Instant.ofEpochMilli(Long.parseLong(matcher.group("epoch")));
        } catch (NumberFormatException error) {
            return null;
        }
    }

    /** Formats a new claim id embedding owner identity and claim time for cross-instance recovery. */
    private String newClaimId(Instant now) {
        return "claim:" + runtime.instanceId() + ":" + UUID.randomUUID() + ":" + now.toEpochMilli();
    }

    /** Returns whether a child run's parent session/run was already cancelled. */
    private boolean parentCancelled(AgentSession session, RunContinuation continuation) {
        if (continuation.subRunDepth() <= 0) {
            return false;
        }
        SessionStore store = session.store();
        Optional<StoredRun> ownRun = store.findRun(session.key(), continuation.runId());
        if (ownRun.isEmpty()) {
            return false;
        }
        String parentSessionId = ownRun.get().parentSessionId();
        String parentRunId = ownRun.get().parentRunId();
        if (parentSessionId == null || parentRunId == null) {
            return false;
        }
        SessionKey parentKey = new SessionKey(
                session.key().tenantId(), session.key().userId(), parentSessionId);
        return store.findRun(parentKey, parentRunId)
                .map(parent -> parent.state() == RunState.CANCELLED)
                .orElse(false);
    }

    /** Returns the live handle or an exact restored handle when a concurrent claim already won. */
    private AgentRun liveOrRestored(AgentSession session, String runId) {
        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
        if (live.isPresent()) {
            return live.get();
        }
        Optional<StoredRun> storedRun = session.store().findRun(session.key(), runId);
        if (storedRun.isPresent() && storedRun.get().state().isTerminal()) {
            return new RestoredAgentRun(session, storedRun.get());
        }
        return RestoredAgentRun.unknownOutcome(
                session,
                runId,
                "Approval batch claim was lost for run " + runId);
    }

    /** Returns a restored terminal run or rejects a run with no resumable approval state. */
    private AgentRun restoredOrInvalid(AgentSession session, String runId) {
        Optional<StoredRun> storedRun = session.store().findRun(session.key(), runId);
        if (storedRun.isPresent() && storedRun.get().state().isTerminal()) {
            return new RestoredAgentRun(session, storedRun.get());
        }
        throw JaException.invalidArgument("No resumable approval batch found for run: " + runId);
    }

    /** Completes any cached or restorable suspended handle with an explicit cancelled result. */
    private void completeCancelledHandle(
            AgentSession session, StoredApprovalBatch stored, String reason) {
        String runId = stored.batch().continuation().runId();
        RunContinuation continuation = stored.batch().continuation();
        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
        DefaultAgentRun run;
        if (live.isPresent()) {
            run = live.get();
        } else {
            // After restart or direct-store cancellation there may be no live handle; build one so
            // the terminal durable run record is still committed as CANCELLED.
            OutputContract<?> contract;
            try {
                contract = session.resolveContract(continuation);
            } catch (RuntimeException error) {
                contract = session.findExplicitContract(runId).orElse(null);
            }
            try {
                run = session.getOrCreateSuspendedRun(runId, contract, continuation);
            } catch (RuntimeException error) {
                return;
            }
        }
        if (run.state().isTerminal()) {
            return;
        }
        String safeReason = SensitiveDataSanitizer.sanitizeDiagnostic(reason, 1_024);
        AgentResult result = new AgentResult(
                session.sessionId(),
                runId,
                RunState.CANCELLED,
                null,
                List.of(),
                continuation.totalUsage(),
                continuation.turnIndex(),
                continuation.activeDuration(),
                safeReason);
        AgentEvent.RunFailed terminalEvent = new AgentEvent.RunFailed(
                session.sessionId(),
                runId,
                JaException.cancelled(safeReason),
                RunState.CANCELLED);
        run.completeCancelledFromWaiting(result, terminalEvent);
    }

    /** Builds explicit unexecuted error results for every frozen call in original call order. */
    private static List<ToolResultMessage> cancellationMessages(
            SuspendedToolBatch batch, String reason, Instant now) {
        List<FrozenToolCall> ordered = new ArrayList<>(batch.calls());
        ordered.sort(Comparator.comparingInt(FrozenToolCall::callIndex));
        List<ToolResultMessage> messages = new ArrayList<>(ordered.size());
        for (FrozenToolCall call : ordered) {
            String text = SensitiveDataSanitizer.sanitizeDiagnostic(
                    "Tool call '" + call.originalCall().name()
                            + "' was cancelled before execution: " + reason,
                    MAX_RESULT_CHARS);
            List<ContentBlock> content = List.of(TextContent.of(text));
            messages.add(new ToolResultMessage(
                    call.originalCall().id(),
                    call.originalCall().name(),
                    content,
                    true,
                    now,
                    Duration.ZERO));
        }
        return messages;
    }

    /** Returns whether any pending approval in the batch is due at the supplied server time. */
    private static boolean hasExpiredPending(StoredApprovalBatch stored, Instant now) {
        for (ApprovalView view : stored.approvals()) {
            if (view.status() == ApprovalStatus.PENDING
                    && !now.isBefore(view.request().expiresAt())) {
                return true;
            }
        }
        return false;
    }

    /** Finds the resolved approval view matching one approval identity. */
    private static ApprovalView findApproval(ApprovalBatchView batch, String approvalId) {
        for (ApprovalView view : batch.approvals()) {
            if (view.request().approvalId().equals(approvalId)) {
                return view;
            }
        }
        return null;
    }

    /** Builds a client-safe approval batch view from durable batch state. */
    private static ApprovalBatchView toView(StoredApprovalBatch stored, Instant now) {
        return new ApprovalBatchView(
                stored.batch().batchId(),
                stored.batch().continuation().runId(),
                stored.batchVersion(),
                stored.batch().expectedSessionVersion(),
                stored.approvals(),
                now);
    }
}
