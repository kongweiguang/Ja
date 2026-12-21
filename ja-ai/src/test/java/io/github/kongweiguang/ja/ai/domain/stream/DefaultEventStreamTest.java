/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.domain.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.domain.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.error.SlowSubscriberException;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Concurrency tests for ordering, backpressure isolation, replay, terminal atomicity, and cleanup.
 *
 * @author kongweiguang
 */
class DefaultEventStreamTest {
    /** Verifies all active subscribers observe the same ordered event sequence. */
    @Test
    void deliversOrderedEventsToMultipleSubscribers() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>();
        List<String> first = new CopyOnWriteArrayList<>();
        List<String> second = new CopyOnWriteArrayList<>();
        CountDownLatch firstDone = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        AutoCloseable firstSubscription = stream.subscribe(subscriber(first, firstDone, new AtomicReference<>()));
        AutoCloseable secondSubscription = stream.subscribe(subscriber(second, secondDone, new AtomicReference<>()));

        stream.emit("one");
        stream.emit("two");
        assertTrue(stream.complete("done"));

        assertTrue(firstDone.await(5, TimeUnit.SECONDS));
        assertTrue(secondDone.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("one", "two"), first);
        assertEquals(List.of("one", "two"), second);
        assertEquals("done", stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        firstSubscription.close();
        secondSubscription.close();
        stream.close();
    }

    /** Verifies a blocked slow callback cannot delay error isolation or a fast subscriber. */
    @Test
    void isolatesSlowSubscriberWithoutBlockingFastSubscriber() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>(2, 8);
        CountDownLatch slowEntered = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        CountDownLatch slowError = new CountDownLatch(1);
        CountDownLatch fastDone = new CountDownLatch(1);
        Semaphore fastProcessed = new Semaphore(0);
        AtomicReference<Throwable> slowFailure = new AtomicReference<>();
        List<String> fastEvents = new CopyOnWriteArrayList<>();

        AutoCloseable slowSubscription = stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<String> event) {
                slowEntered.countDown();
                try {
                    releaseSlow.await();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void onError(Throwable error) {
                slowFailure.set(error);
                slowError.countDown();
            }
        });
        AutoCloseable fastSubscription = stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<String> event) {
                fastEvents.add(event.event());
                fastProcessed.release();
            }

            @Override
            public void onComplete() {
                fastDone.countDown();
            }
        });

        try {
            stream.emit("one");
            assertTrue(slowEntered.await(5, TimeUnit.SECONDS));
            fastProcessed.acquire();
            stream.emit("two");
            fastProcessed.acquire();
            stream.emit("three");
            fastProcessed.acquire();
            stream.emit("four");
            fastProcessed.acquire();

            assertTrue(slowError.await(2, TimeUnit.SECONDS), "Slow error was not prompt");
            assertInstanceOf(SlowSubscriberException.class, slowFailure.get());
            assertTrue(stream.complete("done"));
            assertTrue(fastDone.await(5, TimeUnit.SECONDS));
            assertEquals(List.of("one", "two", "three", "four"), fastEvents);
            assertEquals("done", stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        } finally {
            releaseSlow.countDown();
            slowSubscription.close();
            fastSubscription.close();
            stream.close();
        }
    }

    /** Verifies one subscriber's callback failure cannot terminate its peers or the main result. */
    @Test
    void containsSubscriberCallbackFailure() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>();
        CountDownLatch badError = new CountDownLatch(1);
        CountDownLatch goodDone = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<String> goodEvents = new CopyOnWriteArrayList<>();
        AutoCloseable badSubscription = stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<String> event) {
                throw new IllegalStateException("expected callback failure");
            }

            @Override
            public void onError(Throwable error) {
                failure.set(error);
                badError.countDown();
            }
        });
        AutoCloseable goodSubscription = stream.subscribe(subscriber(goodEvents, goodDone, new AtomicReference<>()));

        stream.emit("one");
        assertTrue(badError.await(5, TimeUnit.SECONDS));
        stream.emit("two");
        stream.complete("done");

        assertTrue(goodDone.await(5, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failure.get());
        assertEquals(List.of("one", "two"), goodEvents);
        assertEquals("done", stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));
        badSubscription.close();
        goodSubscription.close();
        stream.close();
    }

    /** Verifies late subscribers replay retained history and terminal state after result completion. */
    @Test
    void replaysHistoryForLateSubscribers() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>();
        stream.emit("one");
        stream.emit("two");
        assertTrue(stream.complete("terminal", "result"));
        assertEquals("result", stream.result().toCompletableFuture().get(5, TimeUnit.SECONDS));

        assertEquals(List.of("two", "terminal"), payloads(stream.historySince(1)));
        List<String> lateEvents = new CopyOnWriteArrayList<>();
        CountDownLatch lateDone = new CountDownLatch(1);
        AutoCloseable lateSubscription = stream.subscribe(subscriber(lateEvents, lateDone, new AtomicReference<>()));

        assertTrue(lateDone.await(5, TimeUnit.SECONDS));
        assertEquals(List.of("one", "two", "terminal"), lateEvents);
        assertFalse(stream.emit("late"));
        assertFalse(stream.complete("other"));
        lateSubscription.close();
        stream.close();
    }

    /** Verifies cancellation and close are idempotent and release subscriber ownership. */
    @Test
    void cancelsAndClosesIdempotently() throws Exception {
        AtomicInteger cancellationActions = new AtomicInteger();
        DefaultEventStream<String, String> stream = new DefaultEventStream<>(
                2, 2, cancellationActions::incrementAndGet);
        CountDownLatch errorDelivered = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<String> event) {
            }

            @Override
            public void onError(Throwable error) {
                failure.set(error);
                errorDelivered.countDown();
            }
        });

        stream.cancel("stop");
        stream.cancel("again");

        assertTrue(errorDelivered.await(5, TimeUnit.SECONDS));
        stream.close();
        stream.close();
        assertEquals(1, cancellationActions.get());
        assertInstanceOf(JaException.class, failure.get());
        assertEquals(JaErrorCode.CANCELLED, ((JaException) failure.get()).errorCode());
        CompletionException resultFailure = org.junit.jupiter.api.Assertions.assertThrows(
                CompletionException.class,
                () -> stream.result().toCompletableFuture().join());
        assertInstanceOf(JaException.class, resultFailure.getCause());
        awaitActiveSubscribers(stream, 0);
    }

    /** Verifies history is bounded and sequence numbers remain monotonic after eviction. */
    @Test
    void boundsHistoryWithoutReusingSequences() {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>(4, 3);
        for (int index = 1; index <= 5; index++) {
            stream.emit("v" + index);
        }

        List<SequencedEvent<String>> history = stream.historySince(0);
        assertEquals(3, history.size());
        assertEquals(List.of(3L, 4L, 5L), history.stream().map(SequencedEvent::sequence).toList());
        assertEquals(List.of("v3", "v4", "v5"), payloads(history));
        stream.close();
    }

    /** Creates a collecting subscriber with terminal latch. */
    private static EventSubscriber<String> subscriber(
            List<String> events, CountDownLatch done, AtomicReference<Throwable> failure) {
        return new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<String> event) {
                events.add(event.event());
            }

            @Override
            public void onError(Throwable error) {
                failure.set(error);
                done.countDown();
            }

            @Override
            public void onComplete() {
                done.countDown();
            }
        };
    }

    /** Extracts payloads from envelopes. */
    private static List<String> payloads(List<SequencedEvent<String>> events) {
        return events.stream().map(SequencedEvent::event).toList();
    }

    /** Waits for asynchronous dispatch-loop cleanup with a bounded deadline. */
    private static void awaitActiveSubscribers(
            DefaultEventStream<String, String> stream, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (stream.activeSubscriberCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, stream.activeSubscriberCount());
    }
}
