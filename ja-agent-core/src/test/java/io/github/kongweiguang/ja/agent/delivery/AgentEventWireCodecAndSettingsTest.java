/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.agent.session.SessionKey;
import io.github.kongweiguang.ja.agent.store.JournalEvent;
import io.github.kongweiguang.ja.ai.error.JaException;
import io.github.kongweiguang.ja.ai.http.OkHttpTransportOptions;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonCodec;
import io.github.kongweiguang.ja.ai.json.JsonObject;
import io.github.kongweiguang.ja.ai.json.JsonString;
import io.github.kongweiguang.ja.ai.model.AssistantMessage;
import io.github.kongweiguang.ja.ai.model.ModelApi;
import io.github.kongweiguang.ja.ai.model.StopReason;
import io.github.kongweiguang.ja.ai.model.ThinkingContent;
import io.github.kongweiguang.ja.ai.model.ToolCall;
import io.github.kongweiguang.ja.ai.model.Usage;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.ai.stream.SequencedEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Unit tests covering {@link AgentEventWireCodec} {@code deliveryMode} stamping and replay
 * signature stripping, {@link RuntimeSettings} temperature/httpOptions binding,
 * {@link LiveRunEvent} / {@link EventDeliveryOptions} invariants, and
 * {@link InMemoryLiveEventChannel} zero-sequence and bucket-pruning behavior.
 *
 * @author kongweiguang
 */
class AgentEventWireCodecAndSettingsTest {
    private static final JsonCodec JSON_CODEC = new JacksonJsonCodec();
    private static final RunKey RUN_KEY = RunKey.of(new SessionKey("t", "u", "s"), "r1");

    /** Wire frames stamp {@code deliveryMode} and never expose {@code thoughtSignature} or {@code thinkingSignature}. */
    @Test
    void wireCodecStampsDeliveryModeAndStripsOpaqueSignatures() {
        AgentEventWireCodec codec = new AgentEventWireCodec(JSON_CODEC);
        ToolCall signedCall = new ToolCall(
                "call-1",
                "search",
                JsonObject.builder()
                        .put("query", "ja")
                        .put("thoughtSignature", "secret-arg-sig")
                        .put("nested", JsonObject.builder()
                                .put("thinking_signature", "secret-nested-sig")
                                .build())
                        .build(),
                null,
                "secret-tool-thought-sig");
        ThinkingContent signedThinking = new ThinkingContent(
                "reasoning text", "secret-thinking-sig", false);
        AssistantMessage message = new AssistantMessage(
                List.of(signedThinking, signedCall),
                ModelApi.GOOGLE_GEMINI,
                "google",
                "gemini-2.5",
                "resp-1",
                Usage.ZERO,
                StopReason.TOOL_USE,
                null,
                Instant.now(),
                Duration.ofMillis(10));

        WireFrame liveFrame = codec.eventFrame(
                new AgentEvent.MessageEnd(RUN_KEY, "att-1", message), 3L, 9L, 4L, DeliveryMode.LIVE);
        JsonObject liveRoot = (JsonObject) JSON_CODEC.parse(liveFrame.data());
        assertEquals("LIVE", ((JsonString) liveRoot.get("deliveryMode")).value());
        assertFalse(liveFrame.data().contains("thoughtSignature"));
        assertFalse(liveFrame.data().contains("thinkingSignature"));
        assertFalse(liveFrame.data().contains("thinking_signature"));
        assertFalse(liveFrame.data().contains("secret-tool-thought-sig"));
        assertFalse(liveFrame.data().contains("secret-thinking-sig"));
        assertFalse(liveFrame.data().contains("secret-arg-sig"));
        assertFalse(liveFrame.data().contains("secret-nested-sig"));
        assertTrue(liveFrame.data().contains("reasoning text"));

        JournalEvent journalEvent = new JournalEvent(
                RUN_KEY,
                5L,
                "tool.execution_end",
                null,
                JsonObject.builder()
                        .put("toolCallId", "call-1")
                        .put("thoughtSignature", "journal-secret-sig")
                        .put("thinkingSignature", "journal-thinking-sig")
                        .build(),
                Instant.now());
        WireFrame replayFrame = codec.journalFrame(journalEvent, 9L, DeliveryMode.REPLAY);
        JsonObject replayRoot = (JsonObject) JSON_CODEC.parse(replayFrame.data());
        assertEquals("REPLAY", ((JsonString) replayRoot.get("deliveryMode")).value());
        assertFalse(replayFrame.data().contains("thoughtSignature"));
        assertFalse(replayFrame.data().contains("thinkingSignature"));
        assertFalse(replayFrame.data().contains("journal-secret-sig"));
        assertFalse(replayFrame.data().contains("journal-thinking-sig"));
    }

    /** {@link RuntimeSettings} validates {@code temperature} and preserves {@code httpOptions}. */
    @Test
    void runtimeSettingsSupportsTemperatureAndHttpOptions() {
        RuntimeSettings defaults = RuntimeSettings.defaults();
        assertNull(defaults.temperature());
        assertEquals(OkHttpTransportOptions.defaults(), defaults.httpOptions());

        OkHttpTransportOptions customHttp = OkHttpTransportOptions.builder()
                .connectTimeout(Duration.ofSeconds(5))
                .readTimeout(Duration.ofSeconds(45))
                .build();
        RuntimeSettings custom = defaults.toBuilder()
                .temperature(0.25)
                .httpOptions(customHttp)
                .build();
        assertEquals(0.25, custom.temperature());
        assertEquals(customHttp, custom.httpOptions());
        assertEquals(0.25, custom.toBuilder().build().temperature());
        assertEquals(customHttp, custom.toBuilder().build().httpOptions());

        assertThrows(JaException.class, () -> defaults.toBuilder().temperature(-0.1).build());
        assertThrows(JaException.class, () -> defaults.toBuilder().temperature(Double.NaN).build());
        assertThrows(JaException.class, () -> defaults.toBuilder().temperature(Double.POSITIVE_INFINITY).build());
        assertThrows(NullPointerException.class, () -> defaults.toBuilder().httpOptions(null).build());

        // 20-arg backward-compatible constructor populates defaults cleanly.
        RuntimeSettings legacy = new RuntimeSettings(
                defaults.model(),
                defaults.baseUrl(),
                defaults.apiKey(),
                defaults.apiProtocol(),
                defaults.systemPrompt(),
                defaults.thinkingLevel(),
                defaults.maxTokens(),
                defaults.maxTurns(),
                defaults.contextBudget(),
                defaults.contextPolicy(),
                defaults.runBudget(),
                defaults.toolExecutionPolicy(),
                defaults.loopGuardPolicy(),
                defaults.promptCachePolicy(),
                defaults.admissionPolicy(),
                defaults.shutdownTimeout(),
                defaults.executingClaimLease(),
                defaults.sseBufferSize(),
                defaults.sseHeartbeatInterval(),
                defaults.sseMaxTimeout());
        assertNull(legacy.temperature());
        assertEquals(OkHttpTransportOptions.defaults(), legacy.httpOptions());
    }

    /** {@link LiveRunEvent} and {@link EventDeliveryOptions} enforce coordinate and limit bounds. */
    @Test
    void liveRunEventAndOptionsValidation() {
        AgentEvent event = new AgentEvent.RunStarted(RUN_KEY, "default");
        assertTrue(new LiveRunEvent(RUN_KEY, 0L, 0L, 1L, event).hasJournalCursor());
        assertFalse(new LiveRunEvent(RUN_KEY, 1L, 0L, null, event).hasJournalCursor());
        assertThrows(JaException.class, () -> new LiveRunEvent(RUN_KEY, -1L, 0L, null, event));
        assertThrows(JaException.class, () -> new LiveRunEvent(RUN_KEY, 0L, -1L, null, event));
        assertThrows(JaException.class, () -> new LiveRunEvent(RUN_KEY, 0L, 0L, 0L, event));

        assertThrows(JaException.class, () -> new EventDeliveryOptions(
                0, 10, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(10)));
        assertThrows(JaException.class, () -> new EventDeliveryOptions(
                10, 0, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ofSeconds(10)));
        assertThrows(JaException.class, () -> new EventDeliveryOptions(
                10, 10, Duration.ZERO, Duration.ofSeconds(1), Duration.ofSeconds(10)));
        assertThrows(JaException.class, () -> new EventDeliveryOptions(
                10, 10, Duration.ofSeconds(1), Duration.ZERO, Duration.ofSeconds(10)));
        assertThrows(JaException.class, () -> new EventDeliveryOptions(
                10, 10, Duration.ofSeconds(1), Duration.ofSeconds(1), Duration.ZERO));
    }

    /** {@link InMemoryLiveEventChannel} accepts zero {@code liveSequence}, isolates failures, and prunes buckets. */
    @Test
    void inMemoryLiveEventChannelHandlesZeroSequenceAndEvictsFaultySubscribers() throws Exception {
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AtomicInteger goodEvents = new AtomicInteger();
        AtomicInteger errorCallbacks = new AtomicInteger();

        AutoCloseable badSub = channel.subscribe(RUN_KEY, new EventSubscriber<>() {
            @Override
            public void onEvent(SequencedEvent<LiveRunEvent> event) {
                throw new IllegalStateException("bad subscriber");
            }

            @Override
            public void onError(Throwable error) {
                errorCallbacks.incrementAndGet();
            }
        });
        AutoCloseable goodSub = channel.subscribe(RUN_KEY, event -> goodEvents.incrementAndGet());
        assertEquals(1, channel.activeRunCount());
        assertEquals(2, channel.subscriberCount(RUN_KEY));

        LiveRunEvent zeroSeq = new LiveRunEvent(
                RUN_KEY, 0L, 0L, 1L, new AgentEvent.RunStarted(RUN_KEY, "default"));
        channel.publish(RUN_KEY, zeroSeq);
        channel.publish(RUN_KEY, zeroSeq);

        assertEquals(2, goodEvents.get());
        assertEquals(1, errorCallbacks.get());
        assertEquals(1, channel.subscriberCount(RUN_KEY));

        badSub.close();
        goodSub.close();
        assertEquals(0, channel.activeRunCount());
        assertEquals(0, channel.subscriberCount(RUN_KEY));
    }
}
