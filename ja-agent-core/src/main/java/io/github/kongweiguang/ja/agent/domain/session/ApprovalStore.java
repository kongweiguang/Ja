/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.domain.session;

import io.github.kongweiguang.ja.agent.domain.approval.ApprovalSubmission;
import io.github.kongweiguang.ja.agent.domain.approval.RunContinuation;
import io.github.kongweiguang.ja.agent.domain.approval.SuspendedToolBatch;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Atomic approval-batch persistence port inherited by every {@link SessionStore} implementation.
 *
 * <p>Approval state and its frozen recovery checkpoint are stored under the full tenant-scoped
 * {@link SessionKey}. While a session owns an open batch ({@code WAITING}, {@code READY},
 * {@code EXECUTING}, or {@code OUTCOME_UNKNOWN}) direct session appends, tip switches, metadata
 * updates, and deletions are rejected with {@code APPROVAL_CONFLICT} so callers cannot bypass the
 * approval boundary.
 *
 * @author kongweiguang
 */
public interface ApprovalStore {
    /**
     * Finds the session's current non-terminal approval batch, if any.
     *
     * <p>Terminal {@code COMPLETED} and {@code CANCELLED} batches are not returned.
     *
     * @param key full tenant-scoped session identity
     * @return open batch in {@code WAITING}, {@code READY}, {@code EXECUTING}, or
     *     {@code OUTCOME_UNKNOWN} state
     */
    Optional<StoredApprovalBatch> findOpenBatch(SessionKey key);

    /**
     * Finds one approval batch by full session identity and batch identity in any state.
     *
     * @param key full tenant-scoped session identity
     * @param batchId approval batch identity
     * @return stored batch when it belongs to the key, otherwise empty
     */
    Optional<StoredApprovalBatch> findBatch(SessionKey key, String batchId);

    /**
     * Atomically appends the assistant entry and freezes the suspended tool batch.
     *
     * <p>The session compare-and-set append, batch creation in {@code WAITING} state with
     * {@code batchVersion == 0}, and pending approval views all commit or fail together. Pending
     * approvals are derived from {@link SuspendedToolBatch#approvals()} in original order with
     * {@code PENDING} status and no resolution. Rejects with {@code APPROVAL_CONFLICT} when the
     * session already owns an open batch, and with {@link SessionConflictException} when the
     * expected session version or tip is stale.
     *
     * @param key full tenant-scoped session identity
     * @param expectedVersion optimistic-lock session version before appending the assistant entry
     * @param expectedTipEntryId optimistic-lock session tip before appending the assistant entry
     * @param assistantEntry assistant message entry to append with the frozen batch
     * @param batch frozen tool batch belonging to the same key and assistant entry
     * @return session snapshot after the atomic commit
     */
    SessionSnapshot suspendBatch(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch);

    /** Suspends a batch while fencing the run that owns the safe suspension boundary. */
    SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            String ownerId);

    /** Suspends a batch only under the exact current owner-and-generation fence. */
    SessionSnapshot suspendBatchOwned(
            SessionKey key,
            long expectedVersion,
            String expectedTipEntryId,
            SessionEntry assistantEntry,
            SuspendedToolBatch batch,
            RunOwnership ownership);

    /**
     * Records one approval decision atomically and advances the batch version on first write.
     *
     * <p>A duplicate submission with the same already-recorded decision is idempotent
     * ({@code duplicate == true}) and does not increment {@code batchVersion}; a different decision
     * for an already decided approval or a stale {@code expectedSessionVersion} fails with
     * {@code APPROVAL_CONFLICT}. A new human decision whose evaluation time is at or after
     * {@code expiresAt} fails with {@code APPROVAL_EXPIRED}. The runtime may record
     * {@code ApprovalDecision.EXPIRED} to persist the expiry audit fact. Recording a decision never
     * changes the owning session version.
     *
     * @param key full tenant-scoped session identity
     * @param submission decision submission containing approval identity, expected session version,
     *     decision, and reason
     * @param decidedBy authenticated business identity or trusted runtime authority
     * @param now server evaluation time truncated to milliseconds
     * @return updated batch view with duplicate and ready flags
     */
    DecisionWriteResult recordDecision(
            SessionKey key,
            ApprovalSubmission submission,
            String decidedBy,
            Instant now);

    /**
     * Claims a {@code READY} batch for execution exactly once.
     *
     * <p>Only the first caller matching the expected batch version transitions the batch to
     * {@code EXECUTING}, increments {@code batchVersion}, and stores the unique {@code claimId}.
     * Every losing or stale caller receives {@link Optional#empty()} without throwing.
     *
     * @param key full tenant-scoped session identity
     * @param batchId approval batch identity
     * @param expectedBatchVersion optimistic-lock batch version observed by the caller
     * @param claimId unique execution owner identity proposed by the caller
     * @param now server claim time
     * @return exclusive claim when this caller won, otherwise empty
     */
    Optional<ApprovalClaim> claimReadyBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            String claimId,
            Instant now);

    /**
     * Atomically appends all tool-result entries and attachments and closes the executing batch.
     *
     * <p>The stored batch must be {@code EXECUTING} with matching {@code claimId} and
     * {@code batchVersion}; tool results are appended at the frozen session version and tip and
     * the batch transitions to {@code COMPLETED} while incrementing {@code batchVersion}. Retrying
     * completion with the same claim after a committed completion returns the current snapshot
     * without appending duplicate entries. Invalid or conflicting claims fail with
     * {@code APPROVAL_CONFLICT}.
     *
     * @param key full tenant-scoped session identity
     * @param claim winning execution claim previously returned by {@link #claimReadyBatch}
     * @param toolResultBatch tool-result entries and attachments committed with the completion
     * @return session snapshot after the atomic completion
     */
    SessionSnapshot completeBatch(
            SessionKey key,
            ApprovalClaim claim,
            EntryBatch toolResultBatch);

    /**
     * Atomically commits tool results, batch completion, and the advanced post-tool checkpoint.
     *
     * <p>The continuation is encoded through the store's session-scoped attachment writer in the
     * same transaction. No caller needs a second checkpoint append, and a crash cannot expose a
     * completed batch without its recovery accounting.
     */
    SessionSnapshot completeBatch(
            SessionKey key,
            ApprovalClaim claim,
            EntryBatch toolResultBatch,
            RunContinuation postToolContinuation);

    /**
     * Convenience overload for tool-result completion without attachment payloads.
     *
     * @param key full tenant-scoped session identity
     * @param claim winning execution claim previously returned by {@link #claimReadyBatch}
     * @param toolResultEntries tool-result entries committed with the completion
     * @return session snapshot after the atomic completion
     */
    default SessionSnapshot completeBatch(
            SessionKey key,
            ApprovalClaim claim,
            List<SessionEntry> toolResultEntries) {
        return completeBatch(key, claim, EntryBatch.of(toolResultEntries));
    }

    /**
     * Cancels a not-yet-executing batch and appends its cancellation entries atomically.
     *
     * <p>Pending approvals become {@code CANCELLED} without a resolution while already recorded
     * decisions retain their audit resolution. The batch transitions to {@code CANCELLED} and
     * increments {@code batchVersion}. Stale versions or batches already executing or terminal
     * fail with {@code APPROVAL_CONFLICT}.
     *
     * @param key full tenant-scoped session identity
     * @param batchId approval batch identity
     * @param expectedBatchVersion optimistic-lock batch version observed by the caller
     * @param cancellationEntries cancellation result entries appended in call order
     * @param now server cancellation time
     * @return session snapshot after the atomic cancellation
     */
    SessionSnapshot cancelWaitingBatch(
            SessionKey key,
            String batchId,
            long expectedBatchVersion,
            List<SessionEntry> cancellationEntries,
            Instant now);

    /**
     * Marks an executing batch as having an unconfirmed outcome after execution ownership was lost.
     *
     * <p>Transitions {@code EXECUTING} with a matching {@code claimId} to {@code OUTCOME_UNKNOWN},
     * preserves the claim identity, and increments {@code batchVersion}. Repeating the mark with
     * the same claim is idempotent; any other state or claim mismatch fails with
     * {@code APPROVAL_CONFLICT}.
     *
     * @param key full tenant-scoped session identity
     * @param batchId approval batch identity
     * @param claimId execution owner identity that lost confirmation
     * @param now server evaluation time
     */
    void markBatchOutcomeUnknown(
            SessionKey key,
            String batchId,
            String claimId,
            Instant now);

    /**
     * Atomically transitions a still-expired executing batch claim to {@code OUTCOME_UNKNOWN}.
     *
     * <p>Unlike {@link #markBatchOutcomeUnknown}, this method re-verifies inside the same store
     * lock / JDBC {@code FOR UPDATE} transaction that the claim lease is STILL expired at
     * {@code now}. If a concurrent heartbeat renewed {@code claimLeaseExpiresAt} past {@code now}
     * between the caller's read and this call, the method returns {@code false} and leaves the
     * batch in {@code EXECUTING}, preventing a live owner from being falsely marked unknown.
     *
     * <p>Only when the lease is still expired under the lock does the batch transition to
     * {@code OUTCOME_UNKNOWN} and the method return {@code true}. Claim identity, execution state,
     * and (when {@code expectedGeneration > 0}) the run's persisted execution generation must all
     * match; otherwise the method returns {@code false} without mutating state.
     *
     * @param key full tenant-scoped session identity
     * @param batchId approval batch identity
     * @param claimId execution owner identity observed as expired by the caller
     * @param expectedGeneration expected run execution generation, or {@code 0} to skip the check
     * @param now server evaluation time used for the expiry re-check
     * @return {@code true} when the batch was transitioned to {@code OUTCOME_UNKNOWN},
     *     {@code false} when the lease was renewed, the claim changed, or state diverged
     */
    boolean markExpiredBatchOutcomeUnknown(
            SessionKey key,
            String batchId,
            String claimId,
            long expectedGeneration,
            Instant now);

    /**
     * Finds pending approvals whose fixed expiration deadline is at or before {@code now}.
     *
     * <p>Search is restricted to the full tenant/user partition and only includes pending approvals
     * of open waiting batches. Results are ordered by {@code expiresAt} ascending, then session
     * identity, batch identity, and approval identity. The scan is read-only.
     *
     * @param tenantId tenant partition, normalized like {@link SessionKey}
     * @param userId user partition, normalized like {@link SessionKey}
     * @param now server evaluation time; an approval expires when {@code now >= expiresAt}
     * @param limit non-negative maximum number of references to return
     * @return immutable references to due pending approvals
     */
    List<ExpiredApprovalRef> findExpiredApprovals(
            String tenantId,
            String userId,
            Instant now,
            int limit);

    /**
     * Renews the durable execution lease of an {@code EXECUTING} batch owned by {@code claimId}.
     *
     * <p>Every store persists the new absolute deadline atomically and rejects a stale claim;
     * long-running tools therefore remain protected across independent runtimes and restarts.
     *
     * @param key full tenant-scoped session identity
     * @param batchId approval batch identity
     * @param claimId execution owner identity
     * @param newLeaseExpiresAt new absolute lease deadline
     */
    void renewBatchClaimLease(
            SessionKey key, String batchId, String claimId, Instant newLeaseExpiresAt);

    /**
     * Returns the persisted renewable lease deadline for an executing batch when available.
     *
     * @param key full tenant-scoped session identity
     * @param batchId approval batch identity
     * @return absolute lease deadline, or empty for legacy claims without a lease
     */
    Optional<Instant> findBatchClaimLeaseExpiresAt(SessionKey key, String batchId);
}
