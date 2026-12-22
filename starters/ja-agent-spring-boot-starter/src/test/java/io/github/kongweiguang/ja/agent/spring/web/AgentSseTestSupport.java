/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.AgentResult;
import io.github.kongweiguang.ja.agent.run.AgentRun;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.run.RunState;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.agent.store.RunEventJournal;
import io.github.kongweiguang.ja.agent.store.StoredRun;
import io.github.kongweiguang.ja.ai.stream.EventStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Shared recording {@link SseEmitter} and in-memory journal fixtures for thin {@link AgentSseBridge}
 * tests exercising the real core {@link EventDelivery} engine.
 *
 * @author kongweiguang
 */
final class AgentSseTestSupport {
    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern EVENT_PATTERN = Pattern.compile("event:([^\\r\\n]+)");
    private static final Pattern ID_PATTERN = Pattern.compile("id:([^\\r\\n]+)");
    private static final Pattern DATA_PATTERN = Pattern.compile("data:(.+)", Pattern.DOTALL);

    private AgentSseTestSupport() {
    }

    /** Extracts the SSE event name from one captured frame. */
    static String eventNameOf(String frame) {
        Matcher matcher = EVENT_PATTERN.matcher(frame);
        assertThat(matcher.find()).as("SSE frame contains event name: %s", frame).isTrue();
        return matcher.group(1).trim();
    }

    /** Extracts the optional SSE id from one captured frame. */
    static String eventIdOf(String frame) {
        Matcher matcher = ID_PATTERN.matcher(frame);
        return matcher.find() ? matcher.group(1).trim() : null;
    }

    /** Extracts the JSON data payload from one captured SSE frame. */
    static String dataOf(String frame) {
        Matcher matcher = DATA_PATTERN.matcher(frame);
        assertThat(matcher.find()).as("SSE frame contains data: %s", frame).isTrue();
        return matcher.group(1).trim();
    }

    /** Simple in-memory milestone journal scoped to one {@link RunKey} for deterministic replay tests. */
    static final class RecordingJournal implements RunEventJournal {
        private final CopyOnWriteArrayList<JournalEvent> events = new CopyOnWriteArrayList<>();
        private volatile StoredRun snapshot;

        /** Appends one milestone event in cursor order. */
        void append(JournalEvent event) {
            events.add(event);
        }

        /** Sets the authoritative run snapshot returned by {@link #snapshot(RunKey)}. */
        void setSnapshot(StoredRun snapshot) {
            this.snapshot = snapshot;
        }

        @Override
        public List<JournalEvent> readAfter(RunKey runKey, long afterCursor, int limit) {
            return events.stream()
                    .filter(event -> event.run().equals(runKey) && event.cursor() > afterCursor)
                    .limit(limit)
                    .toList();
        }

        @Override
        public long highWatermark(RunKey runKey) {
            return events.stream()
                    .filter(event -> event.run().equals(runKey))
                    .mapToLong(JournalEvent::cursor)
                    .max()
                    .orElse(0L);
        }

        @Override
        public Optional<StoredRun> snapshot(RunKey runKey) {
            StoredRun current = snapshot;
            if (current != null && current.key().equals(runKey)) {
                return Optional.of(current);
            }
            return Optional.empty();
        }
    }

    /** Minimal {@link AgentRun} stub verifying bridge disconnects never invoke {@link #abort}. */
    static final class StubRun implements AgentRun<String> {
        private final RunKey runKey;
        private final AtomicInteger abortCalls = new AtomicInteger();

        StubRun(RunKey runKey) {
            this.runKey = runKey;
        }

        int abortCalls() {
            return abortCalls.get();
        }

        @Override
        public RunKey runKey() {
            return runKey;
        }

        @Override
        public RunState state() {
            return RunState.RUNNING;
        }

        @Override
        public EventStream<AgentEvent, AgentResult<String>> events() {
            throw new UnsupportedOperationException("AgentSseBridge delegates to EventDelivery, not EventStream");
        }

        @Override
        public void abort(String reason) {
            abortCalls.incrementAndGet();
        }
    }

    /** Bridge subclass injecting a {@link RecordingEmitter} without altering delivery logic. */
    static final class TestSseBridge extends AgentSseBridge {
        private final RecordingEmitter emitter = new RecordingEmitter();
        private volatile Duration lastRequestedTimeout;

        TestSseBridge(EventDelivery eventDelivery, Duration heartbeatInterval) {
            super(eventDelivery, heartbeatInterval);
        }

        TestSseBridge(EventDelivery eventDelivery, Duration heartbeatInterval, Duration maxTimeout) {
            super(eventDelivery, heartbeatInterval, maxTimeout);
        }

        RecordingEmitter emitter() {
            return emitter;
        }

        Duration lastRequestedTimeout() {
            return lastRequestedTimeout;
        }

        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            lastRequestedTimeout = timeout;
            return emitter;
        }
    }

    /** In-memory SSE emitter capturing frames and exposing container callbacks for tests. */
    static final class RecordingEmitter extends SseEmitter {
        private final List<String> frames = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch completion = new CountDownLatch(1);
        private volatile Runnable completionCallback;
        private volatile Runnable timeoutCallback;
        private volatile Consumer<Throwable> errorCallback;
        private volatile Throwable failure;
        private volatile boolean failSends;

        RecordingEmitter() {
            super(Long.MAX_VALUE);
        }

        @Override
        public void send(SseEventBuilder builder) throws IOException {
            if (failSends) {
                throw new IOException("simulated client disconnect");
            }
            StringBuilder frame = new StringBuilder();
            for (DataWithMediaType item : builder.build()) {
                frame.append(item.getData());
            }
            frames.add(frame.toString());
        }

        @Override
        public void complete() {
            completion.countDown();
        }

        @Override
        public void completeWithError(Throwable ex) {
            failure = ex;
            completion.countDown();
        }

        @Override
        public void onCompletion(Runnable callback) {
            completionCallback = callback;
        }

        @Override
        public void onTimeout(Runnable callback) {
            timeoutCallback = callback;
        }

        @Override
        public void onError(Consumer<Throwable> callback) {
            errorCallback = callback;
        }

        List<String> frames() {
            synchronized (frames) {
                return List.copyOf(frames);
            }
        }

        Throwable failure() {
            return failure;
        }

        void failNextSends() {
            failSends = true;
        }

        void fireCompletion() {
            Runnable callback = completionCallback;
            if (callback != null) {
                callback.run();
            }
        }

        void fireTimeout() {
            Runnable callback = timeoutCallback;
            if (callback != null) {
                callback.run();
            }
        }

        void fireError(Throwable error) {
            Consumer<Throwable> callback = errorCallback;
            if (callback != null) {
                callback.accept(error);
            }
        }

        void awaitFrames(int expected) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L);
            while (System.nanoTime() < deadline) {
                if (frames.size() >= expected) {
                    return;
                }
                Thread.sleep(10L);
            }
            assertThat(frames).hasSizeGreaterThanOrEqualTo(expected);
        }

        void awaitCompletion() throws InterruptedException {
            assertThat(completion.await(5L, TimeUnit.SECONDS))
                    .as("SSE emitter completed within timeout")
                    .isTrue();
        }
    }
}
