/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store;

/**
 * Lease renewal outcome reported by {@link RunExecutionStore#renew}.
 *
 * <p>Separating {@link #CANCEL_REQUESTED} from {@link #FENCE_LOST} lets an owning worker keep its
 * lease alive during cooperative cancellation cleanup instead of yielding ownership to another node
 * mid-flight.
 *
 * @author kongweiguang
 */
public enum LeaseStatus {
    /** Lease was extended and no cancellation intent is recorded for the run. */
    RENEWED,
    /** Lease was extended while a durable {@link CancellationIntent} awaits cooperative closure. */
    CANCEL_REQUESTED,
    /** Lease was not renewed because ownership changed, expired, or the run reached a terminal state. */
    FENCE_LOST
}
