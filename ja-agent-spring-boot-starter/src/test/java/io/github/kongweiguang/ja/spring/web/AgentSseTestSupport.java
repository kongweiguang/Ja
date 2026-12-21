/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Shared recording transport fixtures for SSE bridge, approval, and structured-output tests.
 *
 * @author kongweiguang
 */
final class AgentSseTestSupport {
    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern SEQUENCE_PATTERN = Pattern.compile("id:(\\d+)");
    private static final Pattern EVENT_PATTERN = Pattern.compile("event:([^\\r\\n]+)");

    /** Prevents instantiation of this test fixture holder. */
    private AgentSseTestSupport() {
    }

    /** Extracts the SSE sequence id used for ordering and replay assertions. */
    static long sequenceOf(String frame) {
        Matcher matcher = SEQUENCE_PATTERN.matcher(frame);
        assertThat(matcher.find()).as("SSE frame contains an id: %s", frame).isTrue();
        return Long.parseLong(matcher.group(1));
    }

    /** Extracts the SSE event name from one serialized frame. */
    static String eventNameOf(String frame) {
        Matcher matcher = EVENT_PATTERN.matcher(frame);
        assertThat(matcher.find()).as("SSE frame contains an event name: %s", frame).isTrue();
        return matcher.group(1).trim();
    }

    /** In-memory SSE transport which exposes container callbacks to the tests. */
    static class RecordingEmitter extends SseEmitter {
        private final List<String> frames = Collections.synchronizedList(new ArrayList<>());
        private final CountDownLatch completion = new CountDownLatch(1);
        private volatile Runnable completionCallback;
        private volatile Consumer<Throwable> errorCallback;

        /** Captures the built SSE frame or simulates a broken client connection. */
        @Override
        public void send(SseEventBuilder builder) throws IOException {
            StringBuilder frame = new StringBuilder();
            for (DataWithMediaType item : builder.build()) {
                frame.append(item.getData());
            }
            frames.add(frame.toString());
        }

        /** Records normal completion without requiring a servlet handler. */
        @Override
        public void complete() {
            completion.countDown();
        }

        /** Records exceptional completion without requiring a servlet handler. */
        @Override
        public void completeWithError(Throwable error) {
            completion.countDown();
        }

        /** Captures the container completion callback. */
        @Override
        public void onCompletion(Runnable callback) {
            completionCallback = callback;
        }

        /** Captures the container error callback. */
        @Override
        public void onError(Consumer<Throwable> callback) {
            errorCallback = callback;
        }

        /** Simulates the servlet container notifying that the client disconnected. */
        void fireCompletion() {
            Objects.requireNonNull(completionCallback, "completionCallback").run();
        }

        /** Simulates the servlet container reporting a broken client connection. */
        void fireError(Throwable error) {
            Objects.requireNonNull(errorCallback, "errorCallback").accept(error);
        }

        /** Returns a stable frame snapshot. */
        List<String> frames() {
            synchronized (frames) {
                return List.copyOf(frames);
            }
        }

        /** Waits for at least the requested number of frames with a bounded test timeout. */
        void awaitFrames(int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (frames.size() < count && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(frames.size()).isGreaterThanOrEqualTo(count);
        }

        /** Waits for normal or exceptional emitter completion. */
        void awaitCompletion() throws InterruptedException {
            assertThat(completion.await(5, TimeUnit.SECONDS)).isTrue();
        }

        /** Returns whether completion or error completion was recorded. */
        boolean isCompleted() {
            return completion.getCount() == 0;
        }
    }

    /** Bridge subclass supplying queued recording emitters without a servlet container. */
    static final class TestSseBridge extends AgentSseBridge {
        private final Queue<RecordingEmitter> pending = new ConcurrentLinkedQueue<>();

        /** Creates a bridge with the requested heartbeat and ordered recording emitters. */
        TestSseBridge(Duration heartbeatInterval, RecordingEmitter... emitters) {
            super(heartbeatInterval);
            pending.addAll(List.of(emitters));
        }

        /** Creates a bridge with an explicit stream epoch and ordered recording emitters. */
        TestSseBridge(Duration heartbeatInterval, String streamEpoch, RecordingEmitter... emitters) {
            super(heartbeatInterval, streamEpoch);
            pending.addAll(List.of(emitters));
        }

        /** Returns the next queued recording transport for this test connection. */
        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            RecordingEmitter next = pending.poll();
            if (next == null) {
                throw new IllegalStateException("No recording emitter queued for connection");
            }
            return next;
        }

        /** Waits briefly until every on-demand drain worker has exited. */
        void awaitNoActiveWriters() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (activeWriterThreadCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(activeWriterThreadCount()).as("active writer virtual threads").isZero();
        }
    }

    /** Controlled run whose abort method is observable and whose stream is driven by tests. */
    static final class FakeRun implements AgentRun {
        private final DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>();
        final AtomicInteger abortInvocations = new AtomicInteger();
        private final String sessionId;
        private final String runId;

        /** Creates a run in the default session and run partition. */
        FakeRun() {
            this("session", "run");
        }

        /** Creates a run with explicit correlation identities. */
        FakeRun(String sessionId, String runId) {
            this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
            this.runId = Objects.requireNonNull(runId, "runId");
        }

        /** Returns the fixed test run id. */
        @Override
        public String runId() {
            return runId;
        }

        /** Returns the fixed test session id. */
        @Override
        public String sessionId() {
            return sessionId;
        }

        /** Returns a non-terminal state; the test controls termination through the stream. */
        @Override
        public RunState state() {
            return RunState.RUNNING;
        }

        /** Returns the controlled event stream. */
        @Override
        public EventStream<AgentEvent, AgentResult> events() {
            return stream;
        }

        /** Records an abort request so any accidental connection-to-run cancellation fails the test. */
        @Override
        public void abort(String reason) {
            abortInvocations.incrementAndGet();
        }

        /** Emits one non-terminal event. */
        void emit(AgentEvent event) {
            stream.emit(event);
        }

        /** Publishes a completed terminal event and result. */
        void complete(AgentResult result) {
            stream.complete(
                    new AgentEvent.RunCompleted(result.sessionId(), result.runId(), result), result);
        }

        /** Publishes a default successful terminal result. */
        void completeSuccessfully() {
            complete(new AgentResult(
                    sessionId,
                    runId,
                    RunState.COMPLETED,
                    null,
                    List.of(),
                    Usage.ZERO,
                    0,
                    Duration.ZERO,
                    null));
        }

        /** Releases the fake stream after the test. */
        void close() {
            stream.close();
        }
    }
}
