/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.domain.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.domain.trace.TraceContext;
import io.github.kongweiguang.ja.agent.domain.trace.TraceScope;
import io.github.kongweiguang.ja.observability.infrastructure.OtelExecutionTraceBridge;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Verifies W3C Trace Context round-trip injection, extraction, virtual-thread activation/restore,
 * invalid header rejection, and reflective factory loading via {@link JaObservability}.
 *
 * @author kongweiguang
 */
class OtelExecutionTraceBridgeTest {
    private static final String TRACEPARENT_A =
            "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final String TRACEPARENT_B =
            "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final String TRACESTATE = "congo=t61rcWkgMzE";

    /** Verifies JaObservability loads OtelExecutionTraceBridge when opentelemetry-api is present. */
    @Test
    void factoryLoadsOtelBridgeWhenApiIsPresent() {
        ExecutionTraceBridge bridge = JaObservability.otelTraceBridge();
        assertInstanceOf(OtelExecutionTraceBridge.class, bridge);
    }

    /** Verifies W3C traceparent and tracestate round-trip through extract and inject. */
    @Test
    void roundTripsW3cTraceHeadersCaseInsensitively() {
        OtelExecutionTraceBridge bridge = OtelExecutionTraceBridge.create();

        TraceContext extracted = bridge.extractHeaders(Map.of(
                "TraceParent", TRACEPARENT_A,
                "TraceState", TRACESTATE));
        assertFalse(extracted.isEmpty());
        assertEquals(TRACEPARENT_A, extracted.traceparent());
        assertEquals(TRACESTATE, extracted.tracestate());

        Map<String, String> injected = bridge.injectHeaders(extracted);
        assertEquals(TRACEPARENT_A, injected.get("traceparent"));
        assertEquals(TRACESTATE, injected.get("tracestate"));
    }

    /** Verifies malformed traceparent headers are rejected and return an empty context. */
    @Test
    void rejectsMalformedOrEmptyHeaders() {
        OtelExecutionTraceBridge bridge = OtelExecutionTraceBridge.create();

        assertTrue(bridge.extractHeaders(null).isEmpty());
        assertTrue(bridge.extractHeaders(Map.of()).isEmpty());
        assertTrue(bridge.extractHeaders(Map.of("traceparent", "not-a-valid-header")).isEmpty());
        assertTrue(bridge.injectHeaders(TraceContext.empty()).isEmpty());
        assertTrue(bridge.injectHeaders(null).isEmpty());
        assertEquals(TraceScope.NOOP, bridge.activate(null));
        assertEquals(TraceScope.NOOP, bridge.activate(TraceContext.empty()));
    }

    /** Verifies capture/activate/close restores outer context cleanly across nested and virtual threads. */
    @Test
    void activatesAndRestoresContextAcrossNestedScopesAndVirtualThreads() throws InterruptedException {
        OtelExecutionTraceBridge bridge = OtelExecutionTraceBridge.create();
        TraceContext outer = new TraceContext(TRACEPARENT_A, TRACESTATE, Map.of());
        TraceContext inner = new TraceContext(TRACEPARENT_B, null, Map.of());

        assertTrue(bridge.capture().isEmpty());

        try (TraceScope outerScope = bridge.activate(outer)) {
            TraceContext capturedOuter = bridge.capture();
            assertEquals(TRACEPARENT_A, capturedOuter.traceparent());
            assertEquals(TRACESTATE, capturedOuter.tracestate());

            try (TraceScope innerScope = bridge.activate(inner)) {
                TraceContext capturedInner = bridge.capture();
                assertEquals(TRACEPARENT_B, capturedInner.traceparent());
                assertNull(capturedInner.tracestate());
            }

            assertEquals(TRACEPARENT_A, bridge.capture().traceparent());

            // Simulate virtual-thread handoff carrying only the immutable TraceContext snapshot.
            AtomicReference<String> vtTraceparent = new AtomicReference<>();
            Thread virtualThread = Thread.ofVirtual().start(() -> {
                assertTrue(bridge.capture().isEmpty());
                try (TraceScope vtScope = bridge.activate(capturedOuter)) {
                    vtTraceparent.set(bridge.capture().traceparent());
                }
                assertTrue(bridge.capture().isEmpty());
            });
            virtualThread.join();
            assertEquals(TRACEPARENT_A, vtTraceparent.get());
        }

        assertTrue(bridge.capture().isEmpty());
    }
}
