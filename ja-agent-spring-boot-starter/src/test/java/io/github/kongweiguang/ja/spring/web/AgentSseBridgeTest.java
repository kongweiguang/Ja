/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.kongweiguang.ja.ai.domain.error.JaException;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.domain.model.ModelApi;
import io.github.kongweiguang.ja.ai.domain.model.StopReason;
import io.github.kongweiguang.ja.ai.domain.model.TextContent;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.DefaultEventStream;
import io.github.kongweiguang.ja.ai.domain.stream.EventStream;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter.DataWithMediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Transport-level tests for replay, ordering, heartbeat, and connection-independent run lifecycle.
 *
 * @author kongweiguang
 */
class AgentSseBridgeTest {
    private static final Pattern SEQUENCE_PATTERN = Pattern.compile("id:(\\d+)");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Replays only events after Last-Event-ID and removes the subscription's own history duplicates. */
    @Test
    void replaysAfterSequenceAndDeduplicatesHistoryAndLiveEvents() throws Exception {
        FakeRun run = new FakeRun();
        run.emit(new AgentEvent.RunStarted("session", "run"));
        run.emit(new AgentEvent.TurnStarted("session", "run", 1));

        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 1, Duration.ofSeconds(5), MAPPER);
            run.emit(new AgentEvent.TurnStarted("session", "run", 2));
            run.completeSuccessfully();

            emitter.awaitFrames(3);
            emitter.awaitCompletion();
            List<String> frames = emitter.frames();
            assertThat(frames).hasSize(3);
            assertThat(frames).extracting(AgentSseBridgeTest::sequenceOf)
                    .containsExactly(2L, 3L, 4L);
            assertThat(frames.get(0)).contains("event:turn_started");
            assertThat(frames.get(1)).contains("event:turn_started");
            assertThat(frames.get(2)).contains("event:run_completed");
            assertThat(frames.get(2)).contains("\"sequence\":4");
        }
        assertThat(run.abortInvocations).hasValue(0);
        run.close();
    }

    /** A client completion removes only its subscription and a later connection can resume the run. */
    @Test
    void disconnectDoesNotAbortRunAndReconnectReplaysMissedEvents() throws Exception {
        FakeRun run = new FakeRun();
        try (TestBridge first = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter firstEmitter = first.emitter;
            first.bridge(run, 0, Duration.ofSeconds(5), MAPPER);
            run.emit(new AgentEvent.RunStarted("session", "run"));
            firstEmitter.awaitFrames(1);

            firstEmitter.fireCompletion();
            run.emit(new AgentEvent.TurnStarted("session", "run", 1));
            run.completeSuccessfully();

            assertThat(run.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state())
                    .isEqualTo(RunState.COMPLETED);
            assertThat(run.abortInvocations).hasValue(0);
            assertThat(firstEmitter.frames()).hasSize(1);

            try (TestBridge reconnected = new TestBridge(Duration.ofSeconds(15))) {
                RecordingEmitter secondEmitter = reconnected.emitter;
                reconnected.bridge(run, 1, Duration.ofSeconds(5), MAPPER);
                secondEmitter.awaitFrames(2);
                secondEmitter.awaitCompletion();
                assertThat(secondEmitter.frames())
                        .extracting(AgentSseBridgeTest::sequenceOf)
                        .containsExactly(2L, 3L);
                assertThat(secondEmitter.frames().get(1)).contains("event:run_completed");
            }
        }
        assertThat(run.abortInvocations).hasValue(0);
        run.close();
    }

    /** Scheduler timeout cleans up the connection without cancelling the background execution. */
    @Test
    void timeoutDoesNotAbortRun() throws Exception {
        FakeRun run = new FakeRun();
        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 0, Duration.ofMillis(30), MAPPER);

            emitter.awaitCompletion();
            assertThat(run.abortInvocations).hasValue(0);
            run.emit(new AgentEvent.RunStarted("session", "run"));
            run.completeSuccessfully();
            assertThat(run.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state())
                    .isEqualTo(RunState.COMPLETED);
            assertThat(run.abortInvocations).hasValue(0);
        }
        run.close();
    }

    /** A container error callback also leaves the background run independent of the connection. */
    @Test
    void clientErrorDoesNotAbortRun() throws Exception {
        FakeRun run = new FakeRun();
        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER);
            run.emit(new AgentEvent.RunStarted("session", "run"));
            emitter.awaitFrames(1);

            emitter.fireError(new IOException("client gone"));
            run.emit(new AgentEvent.TurnStarted("session", "run", 1));
            run.completeSuccessfully();

            assertThat(run.result().toCompletableFuture().get(5, TimeUnit.SECONDS).state())
                    .isEqualTo(RunState.COMPLETED);
            assertThat(run.abortInvocations).hasValue(0);
            assertThat(emitter.frames()).hasSize(1);
        }
        run.close();
    }

    /** Emits comment keep-alive frames while an otherwise idle connection remains open. */
    @Test
    void sendsHeartbeatComments() throws Exception {
        FakeRun run = new FakeRun();
        try (TestBridge bridge = new TestBridge(Duration.ofMillis(20))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER);

            emitter.awaitFrames(1);
            assertThat(emitter.frames().getFirst()).startsWith(":keep-alive");
            emitter.fireCompletion();
        }
        assertThat(run.abortInvocations).hasValue(0);
        run.close();
    }

    /** Serializes a flat safe DTO and redacts credential-shaped tool arguments and error causes. */
    @Test
    void serializerIsFlatAndRedactsSensitiveInternals() {
        AgentEvent.ToolExecutionStart event = new AgentEvent.ToolExecutionStart(
                "session",
                "run",
                "call-1",
                "dangerousTool",
                JsonObject.builder()
                        .put("apiKey", "do-not-expose")
                        .put("nested", JsonObject.builder().put("password", "also-secret").build())
                        .put("value", "visible")
                        .build());
        String json = new AgentEventSerializer(MAPPER).serialize(event);

        assertThat(json).contains("\"type\":\"tool_start\"");
        assertThat(json).contains("\"value\":\"visible\"");
        assertThat(json).contains("[redacted]");
        assertThat(json).doesNotContain("do-not-expose", "also-secret");

        JaException failure = JaException.internalError("safe failure", new RuntimeException("secret cause"));
        String failureJson = new AgentEventSerializer(MAPPER).serialize(
                new AgentEvent.RunFailed("session", "run", failure, RunState.FAILED));
        assertThat(failureJson).contains("safe failure", "run_failed");
        assertThat(failureJson).doesNotContain("secret cause", "stackTrace", "cause");
    }

    /** Keeps terminal token accounting authoritative when a final assistant message is present. */
    @Test
    void terminalResultKeepsTotalUsage() throws Exception {
        Usage total = new Usage(10, 20, 0, 0, 0, 30);
        Usage lastMessage = new Usage(1, 2, 0, 0, 0, 3);
        AssistantMessage message = new AssistantMessage(
                List.of(TextContent.of("done")),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                lastMessage,
                StopReason.STOP,
                null,
                Instant.now(),
                Duration.ZERO);
        AgentResult result = new AgentResult(
                "session", "run", RunState.COMPLETED, message, List.of(), total, 1, Duration.ZERO, null);

        String json = new AgentEventSerializer(MAPPER).serialize(
                new AgentEvent.RunCompleted("session", "run", result));

        assertThat(MAPPER.readTree(json).get("totalTokens").asLong()).isEqualTo(30);
        assertThat(MAPPER.readTree(json).get("inputTokens").asLong()).isEqualTo(10);
    }

    /** Extracts the SSE id used to verify ordering and replay de-duplication. */
    private static long sequenceOf(String frame) {
        Matcher matcher = SEQUENCE_PATTERN.matcher(frame);
        assertThat(matcher.find()).as("SSE frame contains an id: %s", frame).isTrue();
        return Long.parseLong(matcher.group(1));
    }

    /** Bridge subclass supplying a recording emitter without requiring a servlet container. */
    private static final class TestBridge extends AgentSseBridge {
        private final RecordingEmitter emitter = new RecordingEmitter();

        /** Creates a bridge with the requested heartbeat. */
        private TestBridge(Duration heartbeatInterval) {
            super(heartbeatInterval);
        }

        /** Returns the recording transport for this test connection. */
        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            return emitter;
        }
    }

    /** In-memory SSE transport which exposes container callbacks to the tests. */
    private static final class RecordingEmitter extends SseEmitter {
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
    }

    /** Controlled run whose abort method is observable and deliberately has no other side effect. */
    private static final class FakeRun implements AgentRun {
        private final DefaultEventStream<AgentEvent, AgentResult> stream = new DefaultEventStream<>();
        private final AtomicInteger abortInvocations = new AtomicInteger();

        /** Returns the fixed test run id. */
        @Override
        public String runId() {
            return "run";
        }

        /** Returns the fixed test session id. */
        @Override
        public String sessionId() {
            return "session";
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

        /** Publishes a successful terminal event and result. */
        void completeSuccessfully() {
            AgentResult result = new AgentResult(
                    "session",
                    "run",
                    RunState.COMPLETED,
                    null,
                    List.of(),
                    Usage.ZERO,
                    0,
                    Duration.ZERO,
                    null);
            stream.complete(new AgentEvent.RunCompleted("session", "run", result), result);
        }

        /** Releases the fake stream after the test. */
        void close() {
            stream.close();
        }
    }
}
