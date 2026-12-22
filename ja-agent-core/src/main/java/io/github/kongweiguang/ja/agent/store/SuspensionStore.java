/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.store.command.SuspensionSubmitResult;

import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.suspension.DueSuspension;
import io.github.kongweiguang.ja.agent.suspension.SuspensionBatch;
import io.github.kongweiguang.ja.agent.suspension.SuspensionSubmission;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Durable storage port for unified {@link SuspensionBatch} workflows covering tool approvals,
 * interactive user input, and child-run waits.
 *
 * @author kongweiguang
 */
public interface SuspensionStore {
    /** Finds the run's currently open ({@code OPEN} or {@code READY}) suspension batch, if any. */
    Optional<SuspensionBatch> findOpen(RunKey runKey);

    /** Finds one suspension batch by run and batch identity in any lifecycle state. */
    Optional<SuspensionBatch> findBatch(RunKey runKey, String batchId);

    /**
     * Atomically records one submission or expiry against {@code batchId}, advancing the batch to
     * {@code READY} when the final pending item settles.
     */
    SuspensionSubmitResult submit(
            RunKey runKey, String batchId, SuspensionSubmission submission, Instant now);

    /**
     * Atomically cancels an open ({@code OPEN} or {@code READY}) suspension batch for
     * {@code runKey}, marking all {@code PENDING} items as {@code CANCELLED} and transitioning the
     * batch to {@code CANCELLED}.
     *
     * @return the updated cancelled batch, or empty when no open or ready batch exists
     */
    Optional<SuspensionBatch> cancelOpen(RunKey runKey, String actor, String reason, Instant now);

    /**
     * Scans pending suspension items whose expiration deadline is at or before {@code now} paired
     * with their owning run and batch keys, using a deterministic composite
     * {@link DueSuspensionCursor} ordered by
     * {@code (itemId, tenantId, userId, sessionId, runId, batchId)}.
     */
    List<DueSuspension> findDue(Instant now, int limit, DueSuspensionCursor after);
}
