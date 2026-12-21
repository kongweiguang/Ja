/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.application;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SensitiveDataSanitizer;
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

/**
 * Coordinates durable approval suspension, single-decision CAS writes, exclusive batch claims,
 * expiration, waiting abort, and unknown-outcome blocking.
 *
 * @author kongweiguang
 */
final class ApprovalCoordinator {
    private static final int MAX_ABORT_RETRIES = 16;
    private static final int MAX_RESULT_CHARS = 4_096;
    private static final String SYSTEM_EXPIRY_DECIDED_BY = "system:expiry";
    private static final String EXPIRY_REASON = "Approval timed out";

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
        session.store().suspendBatch(
                session.key(),
                snapshot.version(),
                snapshot.tipEntryId(),
                assistantEntry,
                suspended);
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
                            && isOrphanedExecuting(session, stored))) {
                ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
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
                        && isOrphanedExecuting(session, current))) {
            ApprovalRecovery.verifyNotOrphanedExecuting(store, key, current, now);
        }
        if (current.state() == ApprovalBatchStatus.READY) {
            return tryClaimAndResume(session, current.batch().batchId(), runId);
        }
        if (current.state() == ApprovalBatchStatus.EXECUTING) {
            return liveOrRestored(session, runId);
        }
        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
        if (live.isPresent()) {
            return live.get();
        }
        RunContinuation continuation = current.batch().continuation();
        OutputContract<?> contract =
                ApprovalRecovery.resolveAndVerifyContract(runtime, continuation).orElse(null);
        return session.getOrCreateSuspendedRun(runId, contract, continuation);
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
                if (isOrphanedExecuting(session, stored)) {
                    ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
                }
                return liveOrRestored(session, runId);
            } else if (stored.state() == ApprovalBatchStatus.WAITING) {
                Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
                if (live.isPresent()) {
                    return live.get();
                }
                RunContinuation continuation = stored.batch().continuation();
                OutputContract<?> contract =
                        ApprovalRecovery.resolveAndVerifyContract(runtime, continuation).orElse(null);
                return session.getOrCreateSuspendedRun(runId, contract, continuation);
            } else if (stored.state() == ApprovalBatchStatus.READY) {
                return tryClaimAndResume(session, stored.batch().batchId(), runId);
            }
        }
        return restoredOrInvalid(session, runId);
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
            DefaultAgentRun run, ApprovalClaim claim, List<ToolResultMessage> toolResults) {
        Objects.requireNonNull(run, "run");
        Objects.requireNonNull(claim, "claim");
        Objects.requireNonNull(toolResults, "toolResults");
        AgentSession session = run.session();
        SuspendedToolBatch batch = claim.batch();
        Instant now = runtime.clock().instant();
        List<Message> messages = List.<Message>copyOf(toolResults);
        EntryBatch entryBatch = session.encodeMessages(
                messages,
                batch.expectedTipEntryId(),
                batch.expectedSessionVersion(),
                now);
        return session.store().completeBatch(session.key(), claim, entryBatch);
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
            EntryBatch entryBatch = session.encodeMessages(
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
            if (isOrphanedExecuting(session, stored)) {
                ApprovalRecovery.verifyNotOrphanedExecuting(store, key, stored, now);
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
        OutputContract<?> contract =
                ApprovalRecovery.resolveAndVerifyContract(runtime, continuation).orElse(null);
        String claimId = "claim-" + UUID.randomUUID();
        inFlightClaims.add(claimId);
        try {
            Optional<ApprovalClaim> claimed =
                    store.claimReadyBatch(key, batchId, stored.batchVersion(), claimId, now);
            if (claimed.isEmpty()) {
                return liveOrRestored(session, runId);
            }
            ApprovalClaim claim = claimed.get();
            DefaultAgentRun run = session.getOrCreateSuspendedRun(runId, contract, continuation);
            if (!session.claimExecutionSlot(run)) {
                markOutcomeUnknown(session, claim);
                throw JaException.runOutcomeUnknown(
                        "Tool batch " + batchId
                                + " was claimed but the session execution slot is busy; automatic replay is blocked");
            }
            run.scheduleResume(claim);
            return run;
        } finally {
            inFlightClaims.remove(claimId);
        }
    }

    /** Returns whether an executing batch has no live non-terminal owner in this process. */
    private boolean isOrphanedExecuting(AgentSession session, StoredApprovalBatch stored) {
        if (stored.state() != ApprovalBatchStatus.EXECUTING) {
            return false;
        }
        if (stored.claimId() != null && inFlightClaims.contains(stored.claimId())) {
            return false;
        }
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

    /** Completes any cached suspended handle with an explicit cancelled result. */
    private void completeCancelledHandle(
            AgentSession session, StoredApprovalBatch stored, String reason) {
        String runId = stored.batch().continuation().runId();
        Optional<DefaultAgentRun> live = session.findLiveOrSuspendedRun(runId);
        if (live.isEmpty()) {
            return;
        }
        DefaultAgentRun run = live.get();
        if (run.state().isTerminal()) {
            return;
        }
        RunContinuation continuation = stored.batch().continuation();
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
