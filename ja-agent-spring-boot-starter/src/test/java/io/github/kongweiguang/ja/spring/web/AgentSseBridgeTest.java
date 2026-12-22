/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.MAPPER;
import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.dataOf;
import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.eventIdOf;
import static io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.eventNameOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.kongweiguang.ja.agent.application.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.application.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.domain.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.governance.RunAccounting;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.JournalEvent;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.infrastructure.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import io.github.kongweiguang.ja.ai.domain.model.Usage;
import io.github.kongweiguang.ja.ai.domain.stream.SequencedEvent;
import io.github.kongweiguang.ja.ai.infrastructure.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.RecordingEmitter;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.RecordingJournal;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.StubRun;
import io.github.kongweiguang.ja.spring.web.AgentSseTestSupport.TestSseBridge;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Verifies the thin {@link AgentSseBridge} delegates replay, dual-cursor handling, gap frames,
 * heartbeats, suspension completion, and disconnect isolation directly to core {@link EventDelivery}
 * (SP04, SP05, SP06, SP07).
 *
 * @author kongweiguang
 */
class AgentSseBridgeTest {
    private static final Instant NOW = Instant.parse("2026-12-22T07:00:00Z");
    private static final RunKey RUN_KEY = RunKey.of(new SessionKey("t1", "u1", "s1"), "run-1");
    private static final long STREAM_EPOCH = 42L;

    /** Replays milestones strictly after {@code Last-Event-ID} and delivers live terminal completion. */
    @Test
    void replaysFromJournalCursorAndStreamsLiveCompletion() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(
                journal, channel, new AgentEventWireCodec(new JacksonJsonCodec()), 64, STREAM_EPOCH);

        journal.append(new JournalEvent(RUN_KEY, 1L, "run.started", "e1", JsonObject.empty(), NOW));
        journal.append(new JournalEvent(
                RUN_KEY, 2L, "turn.started", "e2", JsonObject.builder().put("turnIndex", 1).build(), NOW));

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            RecordingEmitter emitter = bridge.emitter();
            bridge.bridge(RUN_KEY, "1:" + STREAM_EPOCH + ":0", Duration.ofSeconds(5L));
            emitter.awaitFrames(1);

            AgentResult<String> result = new AgentResult<>(
                    RUN_KEY, RunState.COMPLETED, null, "ok", Usage.ZERO,
                    RunAccounting.ZERO, 1, Duration.ofMillis(10L), null, "done");
            channel.publish(RUN_KEY, new SequencedEvent<>(
                    1L, NOW, new AgentEvent.RunCompleted(RUN_KEY, result)));

            emitter.awaitFrames(2);
            emitter.awaitCompletion();

            List<String> frames = emitter.frames();
            assertThat(eventNameOf(frames.get(0))).isEqualTo("turn.started");
            assertThat(eventIdOf(frames.get(0))).isEqualTo("2:" + STREAM_EPOCH + ":0");
            assertThat(eventNameOf(frames.get(1))).isEqualTo("run.completed");
            assertThat(eventIdOf(frames.get(1))).isEqualTo("2:" + STREAM_EPOCH + ":1");
            assertThat(bridge.activeConnectionCount()).isZero();
        }
    }

    /** Emits an explicit {@code stream.gap} frame when the client's stream epoch changed. */
    @Test
    void emitsGapFrameWhenStreamEpochChanges() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(
                journal, channel, new AgentEventWireCodec(new JacksonJsonCodec()), 64, STREAM_EPOCH);

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            RecordingEmitter emitter = bridge.emitter();
            bridge.bridge(RUN_KEY, new DeliveryCursor(0L, 99L, 5L), Duration.ofSeconds(5L));
            emitter.awaitFrames(1);

            String frame = emitter.frames().get(0);
            assertThat(eventNameOf(frame)).isEqualTo("stream.gap");
            JsonNode payload = MAPPER.readTree(dataOf(frame));
            assertThat(payload.path("reason").asText()).isEqualTo("stream_epoch_changed");
        }
    }

    /** Emits keep-alive heartbeats while a stream remains idle. */
    @Test
    void emitsHeartbeatWhileIdle() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(
                journal, channel, new AgentEventWireCodec(new JacksonJsonCodec()), 64, STREAM_EPOCH);

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofMillis(40L))) {
            RecordingEmitter emitter = bridge.emitter();
            bridge.bridge(RUN_KEY, (String) null, Duration.ofSeconds(5L));
            emitter.awaitFrames(1);
            assertThat(eventNameOf(emitter.frames().get(0))).isEqualTo("heartbeat");
            assertThat(dataOf(emitter.frames().get(0))).isEqualTo("{}");
        }
    }

    /** Completes the HTTP connection cleanly when a {@code run.suspended} milestone is emitted (SP06). */
    @Test
    void completesEmitterOnRunSuspended() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(
                journal, channel, new AgentEventWireCodec(new JacksonJsonCodec()), 64, STREAM_EPOCH);

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            RecordingEmitter emitter = bridge.emitter();
            bridge.bridge(RUN_KEY, (String) null, Duration.ofSeconds(5L));
            channel.publish(RUN_KEY, new SequencedEvent<>(
                    1L, NOW, new AgentEvent.RunSuspended(RUN_KEY, "batch-1", 1)));

            emitter.awaitFrames(1);
            emitter.awaitCompletion();
            assertThat(eventNameOf(emitter.frames().get(0))).isEqualTo("run.suspended");
            assertThat(bridge.activeConnectionCount()).isZero();
        }
    }

    /** Disconnect, timeout, error, and bridge close detach only the subscription without aborting runs. */
    @Test
    void disconnectTimeoutErrorAndCloseNeverAbortUnderlyingRun() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(
                journal, channel, new AgentEventWireCodec(new JacksonJsonCodec()), 64, STREAM_EPOCH);
        StubRun run = new StubRun(RUN_KEY);

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            bridge.bridge(run, (String) null, Duration.ofSeconds(5L));
            assertThat(bridge.activeConnectionCount()).isEqualTo(1);
            bridge.emitter().fireCompletion();
            assertThat(bridge.activeConnectionCount()).isZero();
            assertThat(channel.subscriberCount(RUN_KEY)).isZero();
        }

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            bridge.bridge(run, (String) null, Duration.ofSeconds(5L));
            bridge.emitter().fireTimeout();
            bridge.emitter().awaitCompletion();
            assertThat(bridge.activeConnectionCount()).isZero();
            assertThat(channel.subscriberCount(RUN_KEY)).isZero();
        }

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            bridge.bridge(run, (String) null, Duration.ofSeconds(5L));
            bridge.emitter().fireError(new RuntimeException("boom"));
            assertThat(bridge.activeConnectionCount()).isZero();
            assertThat(channel.subscriberCount(RUN_KEY)).isZero();
        }

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            bridge.bridge(run, (String) null, Duration.ofSeconds(5L));
            assertThat(bridge.activeConnectionCount()).isEqualTo(1);
            bridge.close();
            assertThat(bridge.activeConnectionCount()).isZero();
            assertThat(channel.subscriberCount(RUN_KEY)).isZero();
        }

        assertThat(run.abortCalls()).isZero();
    }

    /** Isolates a broken emitter write so subsequent live publishing continues cleanly. */
    @Test
    void brokenEmitterWriteDetachesWithoutFailingChannel() throws Exception {
        RecordingJournal journal = new RecordingJournal();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        EventDelivery delivery = new EventDelivery(
                journal, channel, new AgentEventWireCodec(new JacksonJsonCodec()), 64, STREAM_EPOCH);

        try (TestSseBridge bridge = new TestSseBridge(delivery, Duration.ofSeconds(15L))) {
            RecordingEmitter emitter = bridge.emitter();
            emitter.failNextSends();
            bridge.bridge(RUN_KEY, (String) null, Duration.ofSeconds(5L));

            channel.publish(RUN_KEY, new SequencedEvent<>(
                    1L, NOW, new AgentEvent.TurnStarted(RUN_KEY, 0, ModelRef.mock("m1"))));
            emitter.awaitCompletion();
            assertThat(emitter.failure()).isNotNull();
            assertThat(bridge.activeConnectionCount()).isZero();
        }
    }
}
