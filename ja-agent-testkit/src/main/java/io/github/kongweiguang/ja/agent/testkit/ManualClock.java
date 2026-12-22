/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe controllable UTC {@link Clock} for deterministic tests of leases, timeouts,
 * suspension expiry, and active-duration accounting.
 *
 * <p>All zone views created via {@link #withZone(ZoneId)} share the same underlying
 * {@link AtomicReference} so advancing or setting time through any handle updates every consumer
 * consistently across virtual threads without sleeping.
 *
 * @author kongweiguang
 */
public final class ManualClock extends Clock {
    /** Default deterministic baseline instant matching Ja test fixtures. */
    public static final Instant DEFAULT_INITIAL = Instant.parse("2026-01-01T00:00:00Z");

    private final AtomicReference<Instant> current;
    private final ZoneId zone;

    /** Creates a UTC manual clock initialized to {@link #DEFAULT_INITIAL}. */
    public ManualClock() {
        this(DEFAULT_INITIAL);
    }

    /** Creates a UTC manual clock initialized to {@code initial}. */
    public ManualClock(Instant initial) {
        this(new AtomicReference<>(Objects.requireNonNull(initial, "initial")), ZoneOffset.UTC);
    }

    /** Creates a manual clock initialized to {@code initial} with an explicit display zone. */
    public ManualClock(Instant initial, ZoneId zone) {
        this(
                new AtomicReference<>(Objects.requireNonNull(initial, "initial")),
                Objects.requireNonNull(zone, "zone"));
    }

    /** Internal constructor sharing the atomic instant reference across zone projections. */
    private ManualClock(AtomicReference<Instant> current, ZoneId zone) {
        this.current = current;
        this.zone = zone;
    }

    /** Creates a UTC manual clock initialized to {@code initial}. */
    public static ManualClock utc(Instant initial) {
        return new ManualClock(initial);
    }

    /** Creates a UTC manual clock initialized to {@link #DEFAULT_INITIAL}. */
    public static ManualClock atDefaultEpoch() {
        return new ManualClock(DEFAULT_INITIAL);
    }

    /**
     * Atomically advances the clock forward by {@code duration} and returns the new instant.
     *
     * <p>Negative durations are rejected because silent backward jumps mask lease and timeout bugs;
     * callers that deliberately test clock skew must use {@link #set(Instant)}.
     */
    public Instant advance(Duration duration) {
        Objects.requireNonNull(duration, "duration");
        if (duration.isNegative()) {
            throw new IllegalArgumentException("advance duration cannot be negative: " + duration);
        }
        return current.updateAndGet(now -> now.plus(duration));
    }

    /** Atomically sets the clock to {@code instant} and returns it. */
    public Instant set(Instant instant) {
        Objects.requireNonNull(instant, "instant");
        current.set(instant);
        return instant;
    }

    /** Returns the current controlled instant. */
    @Override
    public Instant instant() {
        return current.get();
    }

    /** Returns the zone attached to this clock view. */
    @Override
    public ZoneId getZone() {
        return zone;
    }

    /** Returns a view over the same controllable timeline in {@code targetZone}. */
    @Override
    public Clock withZone(ZoneId targetZone) {
        Objects.requireNonNull(targetZone, "targetZone");
        if (zone.equals(targetZone)) {
            return this;
        }
        return new ManualClock(current, targetZone);
    }

    /** Compares zone and current reference identity so map/equality semantics stay predictable. */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ManualClock that)) {
            return false;
        }
        return zone.equals(that.zone) && current.equals(that.current);
    }

    /** Hashes zone and shared instant reference consistently with {@link #equals(Object)}. */
    @Override
    public int hashCode() {
        return 31 * current.hashCode() + zone.hashCode();
    }

    /** Formats the current instant and zone for diagnostic test failure messages. */
    @Override
    public String toString() {
        return "ManualClock[" + current.get() + ", " + zone + "]";
    }
}
