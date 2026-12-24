/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.ai.stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.ai.error.JaErrorCode;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.error.SlowSubscriberException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
        AtomicInteger slowErrors = new AtomicInteger();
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
                slowErrors.incrementAndGet();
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
            assertEquals(1, slowErrors.get());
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

    /**
     * Verifies synchronous result callbacks run after terminal signals can reach subscribers.
     *
     * <p>The latch has no timeout so the bounded producer wait detects a lock-order regression.
     */
    @Test
    void completesResultCallbackAfterSubscriberCompletionSignal() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>();
        CountDownLatch subscriberCompleted = new CountDownLatch(1);
        AutoCloseable subscription = stream.subscribe(
                subscriber(new ArrayList<>(), subscriberCompleted, new AtomicReference<>()));
        ExecutorService completionExecutor = Executors.newSingleThreadExecutor();
        var resultCallback = stream.result()
                .thenRun(() -> awaitUninterruptibly(subscriberCompleted))
                .toCompletableFuture();

        try {
            Future<Boolean> completion = completionExecutor.submit(
                    () -> stream.complete("terminal", "done"));
            assertTrue(completion.get(5, TimeUnit.SECONDS));
            resultCallback.get(5, TimeUnit.SECONDS);
            assertEquals(0, subscriberCompleted.getCount());
        } finally {
            completionExecutor.shutdownNow();
            subscription.close();
            stream.close();
        }
    }

    /**
     * Verifies a synchronous failure handler runs after the subscriber receives its error signal.
     *
     * <p>The bounded producer wait prevents a regression from leaving the test thread stuck.
     */
    @Test
    void completesFailureHandlerAfterSubscriberErrorSignal() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>();
        CountDownLatch subscriberFailed = new CountDownLatch(1);
        AtomicReference<Throwable> subscriberFailure = new AtomicReference<>();
        AutoCloseable subscription = stream.subscribe(
                subscriber(new ArrayList<>(), subscriberFailed, subscriberFailure));
        ExecutorService completionExecutor = Executors.newSingleThreadExecutor();
        var resultCallback = stream.result()
                .handle((value, error) -> {
                    awaitUninterruptibly(subscriberFailed);
                    return null;
                })
                .toCompletableFuture();
        IllegalStateException expected = new IllegalStateException("expected terminal failure");

        try {
            Future<Boolean> failure = completionExecutor.submit(
                    () -> stream.fail("error-event", expected));
            assertTrue(failure.get(5, TimeUnit.SECONDS));
            resultCallback.get(5, TimeUnit.SECONDS);
            assertEquals(0, subscriberFailed.getCount());
            assertEquals(expected, subscriberFailure.get());
        } finally {
            completionExecutor.shutdownNow();
            subscription.close();
            stream.close();
        }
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

    /** Verifies idle open subscriptions retain no dispatch workers and resume cleanly on demand. */
    @Test
    void idleSubscriptionsHoldZeroActiveWorkers() throws Exception {
        int subscriptionCount = 1000;
        DefaultEventStream<String, String> stream = new DefaultEventStream<>(4, 8);
        List<AutoCloseable> handles = new ArrayList<>(subscriptionCount);
        List<List<String>> received = new ArrayList<>(subscriptionCount);
        List<List<Long>> sequences = new ArrayList<>(subscriptionCount);
        CountDownLatch firstRound = new CountDownLatch(subscriptionCount);
        CountDownLatch secondRound = new CountDownLatch(subscriptionCount);
        try {
            for (int index = 0; index < subscriptionCount; index++) {
                List<String> events = Collections.synchronizedList(new ArrayList<>());
                List<Long> eventSequences = Collections.synchronizedList(new ArrayList<>());
                received.add(events);
                sequences.add(eventSequences);
                handles.add(stream.subscribe(new EventSubscriber<>() {
                    @Override
                    public void onEvent(SequencedEvent<String> event) {
                        events.add(event.event());
                        eventSequences.add(event.sequence());
                        if (events.size() == 1) {
                            firstRound.countDown();
                        } else if (events.size() == 2) {
                            secondRound.countDown();
                        }
                    }
                }));
            }

            assertEquals(0, stream.activeWorkerCount());
            assertTrue(stream.emit("wake"));
            assertTrue(firstRound.await(10, TimeUnit.SECONDS));
            awaitActiveWorkers(stream, 0);
            assertEquals(subscriptionCount, stream.activeSubscriberCount());
            assertEquals(0, stream.activeWorkerCount());

            assertTrue(stream.emit("resume"));
            assertTrue(secondRound.await(10, TimeUnit.SECONDS));
            awaitActiveWorkers(stream, 0);
            for (int index = 0; index < subscriptionCount; index++) {
                assertEquals(List.of("wake", "resume"), received.get(index));
                assertEquals(List.of(1L, 2L), sequences.get(index));
            }
        } finally {
            for (AutoCloseable handle : handles) {
                handle.close();
            }
            stream.close();
        }
    }

    /** Verifies concurrent producers and racing subscribers observe every event in strict order. */
    @Test
    void concurrentProducersAndSubscribersPreserveEveryOrderedEvent() throws Exception {
        int producerCount = 4;
        int eventsPerProducer = 250;
        int totalEvents = producerCount * eventsPerProducer;
        int subscriberCount = 8;
        DefaultEventStream<String, String> stream =
                new DefaultEventStream<>(totalEvents + 16, totalEvents + 16);
        List<RecordingSubscriber> subscribers = Collections.synchronizedList(new ArrayList<>());
        List<AutoCloseable> handles = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch emissionStarted = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(producerCount + subscriberCount - 2);
        try {
            for (int index = 0; index < 2; index++) {
                RecordingSubscriber recorder = new RecordingSubscriber();
                subscribers.add(recorder);
                handles.add(stream.subscribe(recorder));
            }
            List<Future<?>> producerFutures = new ArrayList<>();
            for (int producer = 0; producer < producerCount; producer++) {
                int producerId = producer;
                producerFutures.add(pool.submit(() -> {
                    awaitUninterruptibly(startGate);
                    for (int index = 0; index < eventsPerProducer; index++) {
                        if (!stream.emit("p" + producerId + "-" + index)) {
                            throw new AssertionError("stream terminated before producers finished");
                        }
                        emissionStarted.countDown();
                    }
                }));
            }
            List<Future<?>> subscriberFutures = new ArrayList<>();
            for (int index = 2; index < subscriberCount; index++) {
                subscriberFutures.add(pool.submit(() -> {
                    awaitUninterruptibly(startGate);
                    awaitUninterruptibly(emissionStarted);
                    Thread.yield();
                    RecordingSubscriber recorder = new RecordingSubscriber();
                    AutoCloseable handle = stream.subscribe(recorder);
                    subscribers.add(recorder);
                    handles.add(handle);
                }));
            }

            startGate.countDown();
            for (Future<?> future : producerFutures) {
                future.get(10, TimeUnit.SECONDS);
            }
            for (Future<?> future : subscriberFutures) {
                future.get(10, TimeUnit.SECONDS);
            }

            assertTrue(stream.complete("done"));
            assertEquals("done", stream.result().toCompletableFuture().get(10, TimeUnit.SECONDS));
            Set<String> expectedPayloads = new HashSet<>();
            for (int producer = 0; producer < producerCount; producer++) {
                for (int index = 0; index < eventsPerProducer; index++) {
                    expectedPayloads.add("p" + producer + "-" + index);
                }
            }
            assertEquals(subscriberCount, subscribers.size());
            for (RecordingSubscriber recorder : subscribers) {
                assertTrue(recorder.done.await(10, TimeUnit.SECONDS));
                assertNull(recorder.failure.get());
                List<SequencedEvent<String>> events = recorder.events;
                assertEquals(totalEvents, events.size());
                Set<String> actualPayloads = new HashSet<>();
                for (int index = 0; index < totalEvents; index++) {
                    SequencedEvent<String> event = events.get(index);
                    assertEquals(index + 1L, event.sequence());
                    actualPayloads.add(event.event());
                }
                assertEquals(expectedPayloads, actualPayloads);
            }
            awaitActiveWorkers(stream, 0);
            assertEquals(0, stream.activeSubscriberCount());
        } finally {
            for (AutoCloseable handle : handles) {
                handle.close();
            }
            pool.shutdownNow();
            stream.close();
        }
    }

    /** Verifies close interrupts a blocked drain, clears queued items, and emits no callbacks. */
    @Test
    void closeInterruptsActiveDrainAndClearsPendingDeliveries() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>(16, 16);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicInteger callbackCount = new AtomicInteger();
        AtomicReference<Throwable> error = new AtomicReference<>();
        stream.subscribe(new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<String> event) {
                callbackCount.incrementAndGet();
                entered.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException expected) {
                    Thread.currentThread().interrupt();
                    interrupted.countDown();
                }
            }

            @Override
            public void onError(Throwable failure) {
                error.set(failure);
            }
        });
        try {
            stream.emit("one");
            stream.emit("two");
            stream.emit("three");
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            stream.close();
            assertTrue(interrupted.await(5, TimeUnit.SECONDS));
            awaitActiveWorkers(stream, 0);
            assertEquals(1, callbackCount.get());
            assertEquals(0, stream.activeSubscriberCount());
            assertNull(error.get());
            assertFalse(stream.emit("late"));
        } finally {
            stream.close();
        }
    }

    /** Verifies a late subscriber on a terminated stream with full 256/256 history receives all events and completes cleanly. */
    @Test
    void lateSubscriberOnFullTerminatedStreamReceivesHistoryAndCompleteWithoutSlowError() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>(256, 256);
        for (int index = 1; index <= 255; index++) {
            assertTrue(stream.emit("e" + index));
        }
        assertTrue(stream.complete("terminal", "done"));

        List<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch completed = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AutoCloseable handle = stream.subscribe(subscriber(received, completed, failure));

        try {
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertNull(failure.get());
            assertEquals(256, received.size());
            assertEquals("e1", received.get(0));
            assertEquals("e255", received.get(254));
            assertEquals("terminal", received.get(255));
        } finally {
            handle.close();
            stream.close();
        }
    }

    /** Verifies a late subscriber on a failed stream with full 256/256 history receives its real error, not SlowSubscriberException. */
    @Test
    void lateSubscriberOnFullFailedStreamReceivesHistoryAndOriginalError() throws Exception {
        DefaultEventStream<String, String> stream = new DefaultEventStream<>(256, 256);
        for (int index = 1; index <= 255; index++) {
            assertTrue(stream.emit("e" + index));
        }
        JaException original = JaException.providerError("upstream failed", false, 500, null);
        assertTrue(stream.fail("error-event", original));

        List<String> received = new CopyOnWriteArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AutoCloseable handle = stream.subscribe(subscriber(received, done, failure));

        try {
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(original, failure.get());
            assertEquals(256, received.size());
            assertEquals("error-event", received.get(255));
        } finally {
            handle.close();
            stream.close();
        }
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

    /** Waits for asynchronous dispatch-worker cleanup with a bounded deadline. */
    private static void awaitActiveSubscribers(
            DefaultEventStream<String, String> stream, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (stream.activeSubscriberCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, stream.activeSubscriberCount());
    }

    /** Waits for on-demand drain workers to exit with a bounded deadline. */
    private static void awaitActiveWorkers(
            DefaultEventStream<String, String> stream, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (stream.activeWorkerCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, stream.activeWorkerCount());
    }

    /** Awaits a coordination latch inside executor tasks without propagating checked exceptions. */
    private static void awaitUninterruptibly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    /** Collects sequenced events for one subscriber and signals terminal completion. */
    private static final class RecordingSubscriber implements EventSubscriber<String> {
        private final List<SequencedEvent<String>> events = new ArrayList<>();
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        /** Appends one sequenced event on this subscriber's serial drain worker. */
        @Override
        public void onEvent(SequencedEvent<String> event) {
            events.add(event);
        }

        /** Records an unexpected terminal error and releases the waiter. */
        @Override
        public void onError(Throwable error) {
            failure.set(error);
            done.countDown();
        }

        /** Releases the waiter after all queued events have been delivered. */
        @Override
        public void onComplete() {
            done.countDown();
        }
    }
}
