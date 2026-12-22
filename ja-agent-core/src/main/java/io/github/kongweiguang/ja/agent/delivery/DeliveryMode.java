/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

/**
 * Classifies whether a streamed event frame originates from durable journal catch-up replay or
 * from live execution.
 *
 * <p>Clients use this discriminator to avoid terminating a reconnect view on historical
 * {@code run.suspended} or {@code tool.outcome_unknown} milestones that have since progressed.
 *
 * @author kongweiguang
 */
public enum DeliveryMode {
    /** Frame replayed from the durable {@code RunEventJournal}. */
    REPLAY,
    /** Frame delivered directly from the live execution stream. */
    LIVE
}
