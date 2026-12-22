/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

import io.github.kongweiguang.ja.agent.run.ExecutionFence;
import java.util.Objects;

/**
 * Result of {@link RunExecutionStore#renew}, carrying the extended fence and any persisted
 * cancellation intent so the lease owner can stop new side effects while continuing safe cleanup.
 *
 * @author kongweiguang
 * @param status renewal outcome classification
 * @param fence renewed execution fence, required whenever {@code status != LeaseStatus.FENCE_LOST}
 * @param cancellation persisted cancellation intent, required when
 *     {@code status == LeaseStatus.CANCEL_REQUESTED}
 */
public record RenewResult(
        LeaseStatus status,
        ExecutionFence fence,
        CancellationIntent cancellation) {

    /** Enforces status-specific presence invariants for fence and cancellation intent. */
    public RenewResult {
        status = Objects.requireNonNull(status, "status");
        if (status != LeaseStatus.FENCE_LOST && fence == null) {
            throw new IllegalArgumentException("fence is required when status is " + status);
        }
        if (status == LeaseStatus.CANCEL_REQUESTED && cancellation == null) {
            throw new IllegalArgumentException(
                    "cancellation is required when status is CANCEL_REQUESTED");
        }
    }

    /** Creates a successful renewal outcome with no cancellation intent present. */
    public static RenewResult renewed(ExecutionFence fence) {
        return new RenewResult(LeaseStatus.RENEWED, Objects.requireNonNull(fence, "fence"), null);
    }

    /** Creates a successful renewal outcome carrying the durable cancellation intent. */
    public static RenewResult cancelRequested(
            ExecutionFence fence, CancellationIntent cancellation) {
        return new RenewResult(
                LeaseStatus.CANCEL_REQUESTED,
                Objects.requireNonNull(fence, "fence"),
                Objects.requireNonNull(cancellation, "cancellation"));
    }

    /** Creates a renewal failure outcome indicating ownership was lost or the run terminated. */
    public static RenewResult fenceLost() {
        return new RenewResult(LeaseStatus.FENCE_LOST, null, null);
    }

    /** Returns {@code true} while this caller still owns the extended execution lease. */
    public boolean isOwned() {
        return status != LeaseStatus.FENCE_LOST;
    }

    /** Returns {@code true} when a durable cancellation intent requires cooperative shutdown. */
    public boolean isCancelRequested() {
        return status == LeaseStatus.CANCEL_REQUESTED;
    }
}
