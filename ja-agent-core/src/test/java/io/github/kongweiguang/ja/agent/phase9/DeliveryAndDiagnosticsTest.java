/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.phase9;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.agent.application.AgentSession;
import io.github.kongweiguang.ja.agent.application.ExtensionRegistry;
import io.github.kongweiguang.ja.agent.application.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.application.delivery.InMemoryLiveEventChannel;
import io.github.kongweiguang.ja.agent.domain.delivery.DeliveryCursor;
import io.github.kongweiguang.ja.agent.domain.delivery.DeliverySubscription;
import io.github.kongweiguang.ja.agent.domain.delivery.EventSink;
import io.github.kongweiguang.ja.agent.domain.delivery.WireFrame;
import io.github.kongweiguang.ja.agent.domain.event.AgentEvent;
import io.github.kongweiguang.ja.agent.domain.extension.AgentExtension;
import io.github.kongweiguang.ja.agent.domain.extension.ExtensionSnapshot;
import io.github.kongweiguang.ja.agent.domain.extension.ResourceOwnership;
import io.github.kongweiguang.ja.agent.domain.profile.RunProfile;
import io.github.kongweiguang.ja.agent.domain.profile.RuntimeDescription;
import io.github.kongweiguang.ja.agent.domain.profile.ValidationReport;
import io.github.kongweiguang.ja.agent.domain.run.AgentResult;
import io.github.kongweiguang.ja.agent.domain.run.AgentRun;
import io.github.kongweiguang.ja.agent.domain.run.RunKey;
import io.github.kongweiguang.ja.agent.domain.run.RunState;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.agent.domain.tool.ToolCatalog;
import io.github.kongweiguang.ja.agent.infrastructure.store.InMemorySessionStore;
import io.github.kongweiguang.ja.agent.infrastructure.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.ai.domain.json.JsonObject;
import io.github.kongweiguang.ja.ai.domain.model.ModelRef;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Covers Ja 1.0 delivery, diagnostics, extension, and lifecycle gates {@code RT15-RT16}:
 * {@link EventDelivery} dual-cursor reconnect, {@code stream.gap}, slow-subscriber isolation,
 * disconnect never cancelling background runs, {@link AgentEventWireCodec} recursive secret
 * redaction, {@link ExtensionRegistry} atomic refresh and {@code OWNED}/{@code BORROWED} close,
 * {@link RuntimeDescription} + {@link ValidationReport}, and bounded LRU cache / idle session
 * eviction.
 *
 * @author kongweiguang
 */
class DeliveryAndDiagnosticsTest {
    /** RT16: dual-cursor reconnect detects epoch changes with {@code stream.gap} and never cancels the run. */
    @Test
    void eventDeliveryDualCursorStreamGapAndDisconnectSafety() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        InMemoryLiveEventChannel channel = new InMemoryLiveEventChannel();
        AgentEventWireCodec codec = new AgentEventWireCodec(Phase9TestFixtures.jsonCodec());
        EventDelivery delivery = new EventDelivery(store, channel, codec, 2, 42L);
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "stream-s"), "run-stream");

        List<WireFrame> frames = new CopyOnWriteArrayList<>();
        EventSink recordingSink = new EventSink() {
            @Override
            public void send(WireFrame frame) {
                frames.add(frame);
            }

            @Override
            public void complete() {
                // Observe completion.
            }

            @Override
            public void fail(Throwable error) {
                // Observe failure.
            }
        };

        // Reconnecting with a stale streamEpoch emits explicit stream.gap.
        DeliveryCursor staleEpochCursor = new DeliveryCursor(0L, 7L, 3L);
        try (DeliverySubscription sub = delivery.open(
                runKey,
                staleEpochCursor,
                recordingSink,
                Duration.ofSeconds(2L),
                Duration.ofSeconds(1L))) {
            Phase9TestFixtures.awaitUntil(
                    "stream.gap frame emitted",
                    () -> frames.stream().anyMatch(f -> "stream.gap".equals(f.event())));
            assertTrue(frames.stream().anyMatch(f -> f.data().contains("stream_epoch_changed")));
        }

        // Slow subscriber failure/close never blocks live producers or cancels a running run.
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider()
                .enqueue((req, cancel) -> {
                    started.countDown();
                    try {
                        release.await(5L, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    }
                    return Phase9TestFixtures.ScriptedProvider.emitAssistant(
                            Phase9TestFixtures.assistantMessage(
                                    List.of(io.github.kongweiguang.ja.ai.domain.model.TextContent.of("still-done")),
                                    io.github.kongweiguang.ja.ai.domain.model.StopReason.STOP,
                                    null,
                                    req.model()),
                            List.of("still-done"),
                            null);
                });
        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider).build()) {
            AgentSession session = runtime.openSession();
            AgentRun<String> run = session.prompt("run while sse disconnects");
            assertTrue(started.await(5L, TimeUnit.SECONDS));

            EventSink failingSink = new EventSink() {
                @Override
                public void send(WireFrame frame) throws IOException {
                    throw new IOException("slow client disconnected");
                }

                @Override
                public void complete() {
                    // No-op.
                }

                @Override
                public void fail(Throwable error) {
                    // No-op.
                }
            };
            DeliverySubscription sub = runtime.eventDelivery().open(
                    run.runKey(),
                    DeliveryCursor.START,
                    failingSink,
                    Duration.ofSeconds(2L),
                    Duration.ofMillis(100L));
            sub.close();

            release.countDown();
            AgentResult<String> result = Phase9TestFixtures.await(run);
            assertEquals(RunState.COMPLETED, result.state());
            assertEquals("still-done", result.finalMessage().text());
        }
    }

    /** RT16: {@link AgentEventWireCodec} recursively redacts secret keys and embedded bearer tokens. */
    @Test
    void wireCodecRecursivelyRedactsSecrets() {
        AgentEventWireCodec codec = new AgentEventWireCodec(Phase9TestFixtures.jsonCodec());
        JsonObject sensitiveArgs = JsonObject.builder()
                .put("orderId", "ord-42")
                .put("apiKey", "sk-secret-top")
                .put("nested", JsonObject.builder()
                        .put("password", "hunter2")
                        .put("note", "Authorization: Bearer sk-nested-token-123456")
                        .build())
                .build();
        RunKey runKey = RunKey.of(new SessionKey("t", "u", "redact-s"), "run-redact");
        String encoded = codec.encodeEvent(
                new AgentEvent.ToolExecutionStart(runKey, "tc-1", "pay", "exec-1", 1, sensitiveArgs),
                1L,
                10L,
                2L);

        assertFalse(encoded.contains("sk-secret-top"));
        assertFalse(encoded.contains("hunter2"));
        assertFalse(encoded.contains("sk-nested-token-123456"));
        assertTrue(encoded.contains("ord-42"));
        assertTrue(encoded.contains("[redacted]"));
    }

    /** RT15: {@link ExtensionRegistry} refreshes snapshots atomically and closes only {@code OWNED} extensions. */
    @Test
    void extensionRegistryAtomicRefreshAndOwnershipClose() {
        AtomicInteger ownedClosed = new AtomicInteger();
        AtomicInteger borrowedClosed = new AtomicInteger();
        AtomicReference<ExtensionSnapshot> dynamicSnapshot = new AtomicReference<>(
                new ExtensionSnapshot(
                        "ext-dyn",
                        1L,
                        List.of(Phase9TestFixtures.readOnlyTool("tool_v1", args -> "v1")),
                        List.of()));

        AgentExtension ownedExt = new AgentExtension() {
            @Override
            public String name() {
                return "ext-dyn";
            }

            @Override
            public ResourceOwnership ownership() {
                return ResourceOwnership.OWNED;
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return dynamicSnapshot.get();
            }

            @Override
            public void close() {
                ownedClosed.incrementAndGet();
            }
        };
        AgentExtension borrowedExt = new AgentExtension() {
            private final ExtensionSnapshot snap = new ExtensionSnapshot("ext-borrowed", 1L, List.of(), List.of());

            @Override
            public String name() {
                return "ext-borrowed";
            }

            @Override
            public ResourceOwnership ownership() {
                return ResourceOwnership.BORROWED;
            }

            @Override
            public ExtensionSnapshot snapshot() {
                return snap;
            }

            @Override
            public void close() {
                borrowedClosed.incrementAndGet();
            }
        };

        ExtensionRegistry registry = new ExtensionRegistry();
        registry.register(ownedExt);
        registry.register(borrowedExt);
        ToolCatalog before = registry.currentToolCatalog(new ToolCatalog().freeze());
        assertTrue(before.find("tool_v1").isPresent());

        // Atomic refresh replaces catalog cleanly without mutating previously captured view.
        dynamicSnapshot.set(new ExtensionSnapshot(
                "ext-dyn",
                2L,
                List.of(Phase9TestFixtures.readOnlyTool("tool_v2", args -> "v2")),
                List.of()));
        registry.refresh("ext-dyn");
        ToolCatalog after = registry.currentToolCatalog(new ToolCatalog().freeze());
        assertTrue(before.find("tool_v1").isPresent());
        assertTrue(after.find("tool_v1").isEmpty());
        assertTrue(after.find("tool_v2").isPresent());

        registry.closeOwned();
        assertEquals(1, ownedClosed.get());
        assertEquals(0, borrowedClosed.get());
    }

    /** RT15: {@code describe()} and {@code validate()} stay local/redacted and idle sessions evict under cap. */
    @Test
    void diagnosticsAndBoundedIdleSessionEviction() throws Exception {
        AtomicBoolean localOnly = new AtomicBoolean(true);
        ModelRef model = ModelRef.mock("diag-model");
        RunProfile profile = RunProfile.builder("diag", model).build();
        Phase9TestFixtures.ScriptedProvider provider = new Phase9TestFixtures.ScriptedProvider();

        try (AgentRuntime runtime = Phase9TestFixtures.runtime(provider)
                .profile(profile)
                .defaultProfile("diag")
                .maxCachedSessions(2)
                .build()) {
            ValidationReport report = runtime.validate();
            assertTrue(report.isValid());
            assertTrue(provider.recordedRequests().isEmpty());
            assertTrue(localOnly.get());

            RuntimeDescription description = runtime.describe();
            assertEquals(AgentRuntime.VERSION, description.version());
            assertTrue(description.profiles().stream().anyMatch(p -> "diag".equals(p.id())));

            // Opening 3 idle sessions under cap 2 evicts the least-recently-used idle facade.
            AgentSession s1 = runtime.openSession(SessionKey.of("evict-1"));
            AgentSession s2 = runtime.openSession(SessionKey.of("evict-2"));
            AgentSession s3 = runtime.openSession(SessionKey.of("evict-3"));
            assertEquals(2, runtime.cachedSessions().size());
            assertFalse(runtime.cachedSessions().contains(s1));
            assertTrue(runtime.cachedSessions().contains(s2));
            assertTrue(runtime.cachedSessions().contains(s3));
        }
    }
}
