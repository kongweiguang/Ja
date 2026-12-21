/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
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
import io.github.kongweiguang.ja.agent.domain.tool.ToolResult;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

    /** Suspension-aware completion flushes run_suspended and finishes its writer virtual thread. */
    @Test
    void completeOnSuspendFlushesSuspendedFrameAndExitsWriter() throws Exception {
        FakeRun run = new FakeRun();
        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER, true);
            run.emit(new AgentEvent.RunSuspended("session", "run", "batch-1", 1));

            emitter.awaitFrames(1);
            emitter.awaitCompletion();
            assertThat(emitter.frames()).hasSize(1);
            assertThat(emitter.frames().getFirst())
                    .contains("event:run_suspended")
                    .contains("\"streamEpoch\":\"" + bridge.streamEpoch() + "\"");
            awaitWorkersExit(bridge);
            assertThat(bridge.createdWriterThreadCount()).isEqualTo(1);
            assertThat(bridge.finishedWriterThreadCount()).isEqualTo(1);
            assertThat(bridge.activeWriterThreadCount()).isZero();
        }
        run.close();
    }

    /** Closing an idle stream creates no parked writer and finishes its replay thread cleanly. */
    @Test
    void closeIdleConnectionFinishesReplayThreadWithoutParkedWriter() throws Exception {
        FakeRun run = new FakeRun();
        TestBridge bridge = new TestBridge(Duration.ofSeconds(15));
        try (bridge) {
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER);
            bridge.close();
            awaitWorkersExit(bridge);
            assertThat(bridge.createdWriterThreadCount()).isZero();
            assertThat(bridge.finishedWriterThreadCount()).isZero();
            assertThat(bridge.activeWriterThreadCount()).isZero();
            assertThat(bridge.activeReplayThreadCount()).isZero();
        }
        run.close();
    }

    /** Default suspension policy completes the response and leaves no blocked writer thread. */
    @Test
    void defaultSuspensionPolicyCompletesCleanlyWithoutBlockedWriter() throws Exception {
        FakeRun run = new FakeRun();
        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 0, Duration.ofSeconds(5));
            run.emit(new AgentEvent.RunSuspended("session", "run", "batch-1", 1));

            emitter.awaitFrames(1);
            emitter.awaitCompletion();
            awaitWorkersExit(bridge);
            assertThat(emitter.frames()).hasSize(1);
            assertThat(emitter.frames().getFirst())
                    .contains("event:run_suspended")
                    .contains("\"streamEpoch\":\"" + bridge.streamEpoch() + "\"");
            assertThat(bridge.activeWriterThreadCount()).isZero();
            assertThat(bridge.finishedWriterThreadCount())
                    .isEqualTo(bridge.createdWriterThreadCount());
        }
        run.close();
    }

    /** Explicit keep-open mode drains on demand and parks zero writer threads while suspended. */
    @Test
    void keepOpenSuspensionModeParksZeroWriterThreads() throws Exception {
        FakeRun run = new FakeRun();
        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER, false);
            run.emit(new AgentEvent.RunSuspended("session", "run", "batch-1", 1));

            emitter.awaitFrames(1);
            assertThat(emitter.isCompleted()).isFalse();
            awaitWorkersExit(bridge);
            assertThat(bridge.activeWriterThreadCount()).isZero();
            assertThat(bridge.finishedWriterThreadCount())
                    .isEqualTo(bridge.createdWriterThreadCount());

            run.emit(new AgentEvent.RunResumed("session", "run", "batch-1", 1));
            emitter.awaitFrames(2);
            assertThat(emitter.frames().get(1)).contains("event:run_resumed");
            awaitWorkersExit(bridge);
            assertThat(bridge.activeWriterThreadCount()).isZero();

            run.completeSuccessfully();
            emitter.awaitFrames(3);
            emitter.awaitCompletion();
            awaitWorkersExit(bridge);
            assertThat(bridge.activeWriterThreadCount()).isZero();
            assertThat(bridge.finishedWriterThreadCount())
                    .isEqualTo(bridge.createdWriterThreadCount());
        }
        run.close();
    }

    /** Old-epoch cursor resets replay to sequence one instead of suppressing the new stream. */
    @Test
    void reconnectWithPreviousEpochResetsCursorAndReplaysAllNewStreamEvents() throws Exception {
        FakeRun run = new FakeRun();
        run.emit(new AgentEvent.RunStarted("session", "run"));
        run.emit(new AgentEvent.TurnStarted("session", "run", 1));
        run.emit(new AgentEvent.TurnStarted("session", "run", 2));
        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 50, "previous-epoch", Duration.ofSeconds(5), MAPPER, false);
            run.completeSuccessfully();

            emitter.awaitFrames(4);
            emitter.awaitCompletion();
            assertThat(emitter.frames())
                    .extracting(AgentSseBridgeTest::sequenceOf)
                    .containsExactly(1L, 2L, 3L, 4L);
            assertThat(emitter.frames())
                    .extracting(AgentSseBridgeTest::eventNameOf)
                    .containsExactly(
                            "run_started", "turn_started", "turn_started", "run_completed");
            JsonNode firstData = MAPPER.readTree(dataOf(emitter.frames().getFirst()));
            assertThat(firstData.path("streamEpoch").asText()).isEqualTo(bridge.streamEpoch());
            assertThat(firstData.path("streamReset").asBoolean()).isTrue();
            assertThat(firstData.path("previousStreamEpoch").asText()).isEqualTo("previous-epoch");
            assertThat(firstData.path("requestedAfterSequence").asLong()).isEqualTo(50L);
            awaitWorkersExit(bridge);
            assertThat(bridge.activeWriterThreadCount()).isZero();
        }
        run.close();
    }

    /** Last-Event-ID parser accepts epoch:sequence, legacy sequence, and the epoch header. */
    @Test
    void parsesEpochAwareAndLegacyLastEventIdCursors() {
        AgentSseBridge.StreamCursor epochCursor =
                AgentSseBridge.parseLastEventId("epoch-a:42", null);
        assertThat(epochCursor.streamEpoch()).isEqualTo("epoch-a");
        assertThat(epochCursor.afterSequence()).isEqualTo(42L);

        AgentSseBridge.StreamCursor legacyCursor = AgentSseBridge.parseLastEventId("17", null);
        assertThat(legacyCursor.streamEpoch()).isNull();
        assertThat(legacyCursor.afterSequence()).isEqualTo(17L);

        AgentSseBridge.StreamCursor headerCursor =
                AgentSseBridge.parseLastEventId("17", "epoch-header");
        assertThat(headerCursor.streamEpoch()).isEqualTo("epoch-header");
        assertThat(headerCursor.afterSequence()).isEqualTo(17L);

        AgentSseBridge.StreamCursor malformed =
                AgentSseBridge.parseLastEventId("epoch-a:not-a-number", null);
        assertThat(malformed.afterSequence()).isZero();
    }

    /** Same-epoch reconnect with evicted history surfaces an explicit stream_gap frame first. */
    @Test
    void sameEpochReconnectSurfacesEvictedHistoryGapBeforeReplay() throws Exception {
        FakeRun run = new FakeRun(2);
        run.emit(new AgentEvent.RunStarted("session", "run"));
        run.emit(new AgentEvent.TurnStarted("session", "run", 1));
        run.emit(new AgentEvent.TurnStarted("session", "run", 2));
        run.emit(new AgentEvent.TurnStarted("session", "run", 3));
        try (TestBridge bridge = new TestBridge(Duration.ofSeconds(15))) {
            RecordingEmitter emitter = bridge.emitter;
            bridge.bridge(run, 1, Duration.ofSeconds(5), MAPPER, false);
            // Let the reconnect replay snapshot the bounded history before terminal appends evict it.
            emitter.awaitFrames(3);
            run.completeSuccessfully();

            emitter.awaitFrames(4);
            emitter.awaitCompletion();
            List<String> frames = emitter.frames();
            assertThat(AgentSseBridgeTest.eventNameOf(frames.getFirst())).isEqualTo("stream_gap");
            JsonNode gap = MAPPER.readTree(dataOf(frames.getFirst()));
            assertThat(gap.path("requestedAfterSequence").asLong()).isEqualTo(1L);
            assertThat(gap.path("earliestAvailableSequence").asLong()).isEqualTo(3L);
            assertThat(gap.path("streamEpoch").asText()).isEqualTo(bridge.streamEpoch());
            assertThat(frames.subList(1, frames.size()))
                    .extracting(AgentSseBridgeTest::sequenceOf)
                    .containsExactly(3L, 4L, 5L);
        }
        run.close();
    }

    /** A blocked client writer must not delay another connection's heartbeat, events, or timeout cleanup. */
    @Test
    void slowClientSendBlockDoesNotDelayOtherConnectionHeartbeatOrTimeout() throws Exception {
        FakeRun slowRun = new FakeRun();
        FakeRun fastRun = new FakeRun();
        BlockingEmitter slowEmitter = new BlockingEmitter();
        RecordingEmitter fastEmitter = new RecordingEmitter();
        TestBridge bridge = new TestBridge(Duration.ofMillis(40), slowEmitter, fastEmitter);
        try (bridge) {
            bridge.bridge(slowRun, 0, Duration.ofSeconds(5), MAPPER);
            slowRun.emit(new AgentEvent.RunStarted("session", "run"));
            assertThat(slowEmitter.awaitSendStarted(5, TimeUnit.SECONDS)).isTrue();

            long startedNanos = System.nanoTime();
            bridge.bridge(fastRun, 0, Duration.ofMillis(250), MAPPER);
            fastRun.emit(new AgentEvent.RunStarted("session", "run"));
            fastEmitter.awaitFramesContaining("event:run_started", 1);
            fastEmitter.awaitFramesContaining(":keep-alive", 1);
            fastEmitter.awaitCompletion();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);

            assertThat(elapsedMillis).isLessThan(1_500L);
            assertThat(fastEmitter.isCompleted()).isTrue();
            assertThat(slowEmitter.isCompleted()).isFalse();
            assertThat(bridge.activeConnectionCount()).isEqualTo(1);
            assertThat(slowRun.abortInvocations).hasValue(0);
            assertThat(fastRun.abortInvocations).hasValue(0);
        }
        assertThat(bridge.activeConnectionCount()).isZero();
        assertThat(slowEmitter.isCompleted()).isTrue();
        slowRun.close();
        fastRun.close();
    }

    /** Closing while the bridge is still registering callbacks must not create any virtual threads. */
    @Test
    void closeDuringRegistrationPreventsWriterAndReplayCreation() throws Exception {
        FakeRun run = new FakeRun();
        CloseOnCompletionEmitter emitter = new CloseOnCompletionEmitter();
        TestBridge bridge = new TestBridge(Duration.ofSeconds(15), emitter);
        emitter.closeTarget = bridge;
        try (bridge) {
            bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER);

            assertThat(bridge.createdWriterThreadCount()).isZero();
            assertThat(bridge.activeWriterThreadCount()).isZero();
            assertThat(bridge.activeReplayThreadCount()).isZero();
            assertThat(bridge.activeConnectionCount()).isZero();
            assertThat(emitter.isCompleted()).isTrue();
        }
        run.close();
    }

    /** Concurrent bridge and close calls must leave no live writer or replay virtual threads. */
    @Test
    void concurrentBridgeAndCloseNeverLeaksVirtualThreads() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        AtomicInteger unexpectedFailures = new AtomicInteger();
        try {
            for (int iteration = 0; iteration < 200; iteration++) {
                FakeRun run = new FakeRun();
                TestBridge bridge = new TestBridge(Duration.ofSeconds(15));
                CountDownLatch ready = new CountDownLatch(2);
                CountDownLatch start = new CountDownLatch(1);
                Future<?> bridging = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        bridge.bridge(run, 0, Duration.ofSeconds(5), MAPPER);
                    } catch (IllegalStateException expectedWhenClosed) {
                        // The owner closed before this connection finished registering.
                    } catch (Throwable unexpected) {
                        unexpectedFailures.incrementAndGet();
                    }
                    return null;
                });
                Future<?> closing = pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    try {
                        bridge.close();
                    } catch (Throwable unexpected) {
                        unexpectedFailures.incrementAndGet();
                    }
                    return null;
                });

                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                bridging.get(5, TimeUnit.SECONDS);
                closing.get(5, TimeUnit.SECONDS);
                awaitWorkersExit(bridge);
                assertThat(bridge.activeConnectionCount()).isZero();
                run.close();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(unexpectedFailures).hasValue(0);
    }

    /** Redacts structured header keys and denies non-allowlisted argument scalars by default. */
    @Test
    void serializerRedactsStructuredHeaderKeysAndDeniesUnknownScalars() throws Exception {
        AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);
        JsonObject payload = JsonObject.builder()
                .put("x-api-key", "plain-secret")
                .put("x-auth-token", "abc")
                .put("maxTokens", 1024)
                .put("inputTokens", 512)
                .build();

        String argumentsJson = serializer.serialize(new AgentEvent.ToolExecutionStart(
                "session", "run", "call-1", "tool", payload));
        JsonNode arguments = MAPPER.readTree(argumentsJson).get("arguments");
        assertThat(arguments.get("x-api-key").asText()).isEqualTo("[redacted]");
        assertThat(arguments.get("x-auth-token").asText()).isEqualTo("[redacted]");
        assertThat(arguments.get("maxTokens").path("redacted").asBoolean()).isTrue();
        assertThat(arguments.get("maxTokens").path("type").asText()).isEqualTo("number");
        assertThat(arguments.get("inputTokens").path("redacted").asBoolean()).isTrue();
        assertThat(argumentsJson)
                .doesNotContain("plain-secret", "\"abc\"", "1024", "512");

        ToolResult result = ToolResult.of(List.of(TextContent.of("ok")), payload, false);
        String detailsJson = serializer.serialize(new AgentEvent.ToolExecutionEnd(
                "session", "run", "call-1", "tool", result));
        JsonNode details = MAPPER.readTree(detailsJson).get("details");
        assertThat(details.get("x-api-key").asText()).isEqualTo("[redacted]");
        assertThat(details.get("x-auth-token").asText()).isEqualTo("[redacted]");
        assertThat(details.get("maxTokens").asLong()).isEqualTo(1024L);
        assertThat(detailsJson).doesNotContain("plain-secret", "\"abc\"");
    }

    /** Redacts credentials inside tool text and every diagnostic error field, not only JSON keys. */
    @Test
    void serializerSanitizesCredentialsInToolTextAndErrors() {
        AgentEventSerializer serializer = new AgentEventSerializer(MAPPER);
        String bearerSecret = "Bearer abc.def.ghi";
        String skSecret = "sk-live-secret-123";

        ToolResult result = ToolResult.text("tool output " + bearerSecret + " and " + skSecret);
        String toolJson = serializer.serialize(new AgentEvent.ToolExecutionEnd(
                "session", "run", "call-1", "tool", result));
        assertThat(toolJson).contains("[redacted]")
                .doesNotContain("abc.def.ghi", "sk-live-secret-123");

        AssistantMessage assistant = new AssistantMessage(
                List.of(TextContent.of("done")),
                ModelApi.MOCK,
                "mock",
                "test-model",
                null,
                Usage.ZERO,
                StopReason.ERROR,
                "upstream rejected " + bearerSecret + " " + skSecret,
                Instant.now(),
                Duration.ZERO);
        String assistantJson = serializer.serialize(
                new AgentEvent.MessageEnd("session", "run", assistant));
        assertThat(assistantJson).contains("[redacted]")
                .doesNotContain("abc.def.ghi", "sk-live-secret-123");

        AgentResult failedResult = new AgentResult(
                "session",
                "run",
                RunState.FAILED,
                null,
                List.of(),
                Usage.ZERO,
                1,
                Duration.ZERO,
                "terminal " + bearerSecret + " " + skSecret);
        String resultJson = serializer.serialize(
                new AgentEvent.RunCompleted("session", "run", failedResult));
        assertThat(resultJson).contains("[redacted]")
                .doesNotContain("abc.def.ghi", "sk-live-secret-123");

        JaException failure = JaException.internalError(
                "provider failure " + bearerSecret + " " + skSecret, null);
        String failureJson = serializer.serialize(
                new AgentEvent.RunFailed("session", "run", failure, RunState.FAILED));
        assertThat(failureJson).contains("[redacted]")
                .doesNotContain("abc.def.ghi", "sk-live-secret-123");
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
                        .put("status", "visible")
                        .put("value", "hidden-value")
                        .build());
        String json = new AgentEventSerializer(MAPPER).serialize(event);

        assertThat(json).contains("\"type\":\"tool_start\"");
        assertThat(json).contains("\"status\":\"visible\"");
        assertThat(json).doesNotContain("hidden-value");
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

    /** Waits briefly for both virtual-thread worker kinds to finish and asserts none remain active. */
    private static void awaitWorkersExit(AgentSseBridge bridge) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while ((bridge.activeWriterThreadCount() != 0 || bridge.activeReplayThreadCount() != 0)
                && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertThat(bridge.activeWriterThreadCount()).as("active writer virtual threads").isZero();
        assertThat(bridge.activeReplayThreadCount()).as("active replay virtual threads").isZero();
    }

    /** Extracts the SSE id used to verify ordering and replay de-duplication. */
    private static long sequenceOf(String frame) {
        Matcher matcher = SEQUENCE_PATTERN.matcher(frame);
        assertThat(matcher.find()).as("SSE frame contains an id: %s", frame).isTrue();
        return Long.parseLong(matcher.group(1));
    }

    /** Extracts the SSE event name from one serialized frame. */
    private static String eventNameOf(String frame) {
        Matcher matcher = Pattern.compile("event:([^\\r\\n]+)").matcher(frame);
        assertThat(matcher.find()).as("SSE frame contains an event name: %s", frame).isTrue();
        return matcher.group(1).trim();
    }

    /** Extracts the JSON data payload from one serialized SSE frame. */
    private static String dataOf(String frame) {
        return frame.lines()
                .filter(line -> line.startsWith("data:"))
                .findFirst()
                .orElseThrow()
                .substring(5)
                .trim();
    }

    /** Bridge subclass supplying recording emitters without requiring a servlet container. */
    private static final class TestBridge extends AgentSseBridge {
        private final RecordingEmitter emitter;
        private final Queue<RecordingEmitter> pending = new ConcurrentLinkedQueue<>();

        /** Creates a bridge with the requested heartbeat and one default recording emitter. */
        private TestBridge(Duration heartbeatInterval) {
            super(heartbeatInterval);
            emitter = new RecordingEmitter();
            pending.add(emitter);
        }

        /** Creates a bridge serving the ordered emitters for multi-connection isolation tests. */
        private TestBridge(Duration heartbeatInterval, RecordingEmitter first, RecordingEmitter... rest) {
            super(heartbeatInterval);
            emitter = first;
            pending.add(first);
            pending.addAll(List.of(rest));
        }

        /** Returns the next recording transport for this test connection. */
        @Override
        protected SseEmitter createEmitter(Duration timeout) {
            RecordingEmitter next = pending.poll();
            return next == null ? emitter : next;
        }
    }

    /** In-memory SSE transport which exposes container callbacks to the tests. */
    private static class RecordingEmitter extends SseEmitter {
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

        /** Waits for at least the requested number of frames containing a fragment. */
        void awaitFramesContaining(String fragment, int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (matchingFrames(fragment) < count && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(matchingFrames(fragment)).isGreaterThanOrEqualTo(count);
        }

        /** Counts captured frames containing a fragment under the frame monitor. */
        private long matchingFrames(String fragment) {
            synchronized (frames) {
                return frames.stream().filter(frame -> frame.contains(fragment)).count();
            }
        }
    }

    /** Emitter that shuts down its bridge from inside callback registration before start(). */
    private static final class CloseOnCompletionEmitter extends RecordingEmitter {
        private volatile AgentSseBridge closeTarget;

        /** Closes the owning bridge at the exact callback-registration point of bridge(). */
        @Override
        public void onCompletion(Runnable callback) {
            super.onCompletion(callback);
            AgentSseBridge target = closeTarget;
            if (target != null) {
                target.close();
            }
        }
    }

    /** Emitter whose send blocks like a stuck network socket until interrupted or two seconds pass. */
    private static final class BlockingEmitter extends RecordingEmitter {
        private final CountDownLatch sendStarted = new CountDownLatch(1);

        /** Simulates a blocked client write on this connection's dedicated writer thread. */
        @Override
        public void send(SseEventBuilder builder) throws IOException {
            sendStarted.countDown();
            try {
                Thread.sleep(2_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            super.send(builder);
        }

        /** Waits until the writer thread entered the blocked send. */
        boolean awaitSendStarted(long timeout, TimeUnit unit) throws InterruptedException {
            return sendStarted.await(timeout, unit);
        }
    }

    /** Controlled run whose abort method is observable and deliberately has no other side effect. */
    private static final class FakeRun implements AgentRun {
        private final DefaultEventStream<AgentEvent, AgentResult> stream;
        private final AtomicInteger abortInvocations = new AtomicInteger();

        /** Creates a fake run with the default retained-history capacity. */
        FakeRun() {
            this(DefaultEventStream.DEFAULT_HISTORY_CAPACITY);
        }

        /** Creates a fake run with a bounded replay history for gap-detection tests. */
        FakeRun(int historyCapacity) {
            stream = new DefaultEventStream<>(
                    DefaultEventStream.DEFAULT_SUBSCRIBER_CAPACITY, historyCapacity);
        }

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
