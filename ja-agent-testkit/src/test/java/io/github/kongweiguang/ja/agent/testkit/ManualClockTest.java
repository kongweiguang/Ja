/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.testkit;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ManualClock} verifying determinism, shared zone views, bounds checks, and
 * thread-safe advances.
 *
 * @author kongweiguang
 */
final class ManualClockTest {
    /** Verifies default epoch, forward advancement, explicit set, and negative duration rejection. */
    @Test
    void controlsTimeDeterministically() {
        ManualClock clock = ManualClock.atDefaultEpoch();
        Assertions.assertEquals(ZoneOffset.UTC, clock.getZone());
        Assertions.assertEquals(ManualClock.DEFAULT_INITIAL, clock.instant());

        Instant advanced = clock.advance(Duration.ofSeconds(45L));
        Assertions.assertEquals(ManualClock.DEFAULT_INITIAL.plusSeconds(45L), advanced);
        Assertions.assertEquals(advanced, clock.instant());

        Instant target = Instant.parse("2026-06-01T12:30:00Z");
        Assertions.assertEquals(target, clock.set(target));
        Assertions.assertEquals(target, clock.instant());

        Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> clock.advance(Duration.ofMillis(-1L)));
        Assertions.assertEquals(target, clock.instant());
    }

    /** Verifies zone views share one timeline rather than copying an independent timestamp. */
    @Test
    void withZoneSharesTimeline() {
        ManualClock utc = ManualClock.utc(ManualClock.DEFAULT_INITIAL);
        ZoneId tokyo = ZoneId.of("Asia/Tokyo");
        Clock tokyoView = utc.withZone(tokyo);

        Assertions.assertSame(utc, utc.withZone(ZoneOffset.UTC));
        Assertions.assertEquals(tokyo, tokyoView.getZone());
        Assertions.assertEquals(utc.instant(), tokyoView.instant());

        utc.advance(Duration.ofMinutes(10L));
        Assertions.assertEquals(utc.instant(), tokyoView.instant());
    }

    /** Verifies concurrent advances never lose updates. */
    @Test
    void concurrentAdvancesAreAtomic() throws Exception {
        ManualClock clock = ManualClock.utc(ManualClock.DEFAULT_INITIAL);
        int threads = 8;
        int stepsPerThread = 250;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < threads; i++) {
                futures.add(executor.submit(() -> {
                    awaitLatch(start);
                    for (int step = 0; step < stepsPerThread; step++) {
                        clock.advance(Duration.ofMillis(1L));
                    }
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }
        Assertions.assertEquals(
                ManualClock.DEFAULT_INITIAL.plusMillis((long) threads * stepsPerThread),
                clock.instant());
    }

    /** Awaits the start gate while preserving thread interruption semantics. */
    private static void awaitLatch(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted waiting on start latch", error);
        }
    }
}
