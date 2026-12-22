/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import io.github.kongweiguang.ja.ai.error.JaException;
import java.time.Duration;
import java.util.Objects;

/**
 * Validated tuning limits for {@link EventDelivery} and {@link JournalCatchUpCoordinator}.
 *
 * <p>Centralizing these bounds ensures every streaming subscription enforces bounded memory,
 * coalesced cross-node journal polling, keep-alive cadence, and a hard maximum lifetime.
 *
 * @author kongweiguang
 * @param subscriberBufferSize positive per-subscriber bounded live event buffer capacity
 * @param replayPageSize positive page size used when reading durable journal milestones
 * @param journalPollInterval positive interval between coalesced durable journal watermark checks
 * @param heartbeatInterval positive default interval between keep-alive heartbeat frames
 * @param maxSubscriptionLifetime positive upper bound clamping caller-requested stream timeouts
 */
public record EventDeliveryOptions(
        int subscriberBufferSize,
        int replayPageSize,
        Duration journalPollInterval,
        Duration heartbeatInterval,
        Duration maxSubscriptionLifetime) {

    /** Default per-subscriber bounded live event buffer capacity. */
    public static final int DEFAULT_SUBSCRIBER_BUFFER_SIZE = 256;
    /** Default page size used when replaying durable journal milestones. */
    public static final int DEFAULT_REPLAY_PAGE_SIZE = 100;
    /** Default interval between coalesced durable journal watermark polls per run. */
    public static final Duration DEFAULT_JOURNAL_POLL_INTERVAL = Duration.ofSeconds(1);
    /** Default interval between keep-alive heartbeat frames. */
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(15);
    /** Default hard upper bound on a single streaming subscription lifetime. */
    public static final Duration DEFAULT_MAX_SUBSCRIPTION_LIFETIME = Duration.ofMinutes(30);

    private static final EventDeliveryOptions DEFAULTS = new EventDeliveryOptions(
            DEFAULT_SUBSCRIBER_BUFFER_SIZE,
            DEFAULT_REPLAY_PAGE_SIZE,
            DEFAULT_JOURNAL_POLL_INTERVAL,
            DEFAULT_HEARTBEAT_INTERVAL,
            DEFAULT_MAX_SUBSCRIPTION_LIFETIME);

    /** Enforces strictly positive capacities and durations at construction time. */
    public EventDeliveryOptions {
        requirePositive(subscriberBufferSize, "subscriberBufferSize");
        requirePositive(replayPageSize, "replayPageSize");
        requirePositiveDuration(journalPollInterval, "journalPollInterval");
        requirePositiveDuration(heartbeatInterval, "heartbeatInterval");
        requirePositiveDuration(maxSubscriptionLifetime, "maxSubscriptionLifetime");
    }

    /** Returns the shared default delivery options. */
    public static EventDeliveryOptions defaults() {
        return DEFAULTS;
    }

    /** Rejects non-positive integer limits. */
    private static void requirePositive(int value, String name) {
        if (value <= 0) {
            throw JaException.invalidArgument(name + " must be positive");
        }
    }

    /** Rejects null, zero, or negative durations. */
    private static void requirePositiveDuration(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw JaException.invalidArgument(name + " must be positive");
        }
    }
}
