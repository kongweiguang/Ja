/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability.infrastructure;

import io.github.kongweiguang.ja.agent.domain.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.domain.trace.TraceContext;
import io.github.kongweiguang.ja.agent.domain.trace.TraceScope;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapGetter;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional OpenTelemetry {@link ExecutionTraceBridge} propagating W3C Trace Context headers across
 * virtual threads, tool invocations, suspended runs, sub-runs, and outbound MCP HTTP requests.
 *
 * <p>All OpenTelemetry API references are strictly isolated in this class so Micrometer-only
 * deployments without {@code opentelemetry-api} on the runtime classpath load cleanly through
 * {@code JaObservability.otelTraceBridge()}.
 *
 * <p>This bridge is stateless and resolves the active propagator lazily from
 * {@link GlobalOpenTelemetry}, falling back to {@link W3CTraceContextPropagator#getInstance()}
 * whenever global OpenTelemetry remains unconfigured (NOOP).
 *
 * @author kongweiguang
 */
public final class OtelExecutionTraceBridge implements ExecutionTraceBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger(OtelExecutionTraceBridge.class);

    private static final String TRACEPARENT = "traceparent";
    private static final String TRACESTATE = "tracestate";

    private static final TextMapSetter<Map<String, String>> MAP_SETTER =
            (carrier, key, value) -> {
                if (carrier != null && key != null && value != null) {
                    carrier.put(key.toLowerCase(Locale.ROOT), value);
                }
            };

    private static final TextMapGetter<Map<String, String>> CASE_INSENSITIVE_GETTER =
            new TextMapGetter<>() {
                @Override
                public Iterable<String> keys(Map<String, String> carrier) {
                    if (carrier == null || carrier.isEmpty()) {
                        return java.util.List.of();
                    }
                    return carrier.keySet();
                }

                @Override
                public String get(Map<String, String> carrier, String key) {
                    if (carrier == null || key == null) {
                        return null;
                    }
                    String exact = carrier.get(key);
                    if (exact != null) {
                        return exact;
                    }
                    for (Map.Entry<String, String> entry : carrier.entrySet()) {
                        String candidate = entry.getKey();
                        if (candidate != null && candidate.equalsIgnoreCase(key)) {
                            return entry.getValue();
                        }
                    }
                    return null;
                }
            };

    /** Creates a stateless OpenTelemetry W3C Trace Context bridge. */
    public OtelExecutionTraceBridge() {
    }

    /** Creates a stateless OpenTelemetry W3C Trace Context bridge. */
    public static OtelExecutionTraceBridge create() {
        return new OtelExecutionTraceBridge();
    }

    /**
     * Captures the active OpenTelemetry {@link Context} into a framework-neutral
     * {@link TraceContext}, returning {@link TraceContext#empty()} when no context is active or on
     * propagation failure.
     */
    @Override
    public TraceContext capture() {
        try {
            Map<String, String> carrier = new LinkedHashMap<>();
            resolvePropagator().inject(Context.current(), carrier, MAP_SETTER);
            return toTraceContext(carrier, Map.of());
        } catch (Throwable failure) {
            LOGGER.debug("Failed to capture OpenTelemetry trace context", failure);
            return TraceContext.empty();
        }
    }

    /**
     * Activates the supplied {@link TraceContext} on the current execution thread.
     *
     * <p>When a {@code traceparent} header is present, extraction starts from
     * {@link Context#root()} so unrelated caller spans on pooled virtual threads do not leak into
     * resumed runs or sub-runs.
     */
    @Override
    public TraceScope activate(TraceContext context) {
        try {
            if (context == null || context.isEmpty()) {
                return TraceScope.NOOP;
            }
            Map<String, String> carrier = toCarrier(context);
            Context base = hasText(context.traceparent()) ? Context.root() : Context.current();
            Context extracted = resolvePropagator().extract(base, carrier, CASE_INSENSITIVE_GETTER);
            Scope scope = extracted.makeCurrent();
            return () -> closeQuietly(scope);
        } catch (Throwable failure) {
            LOGGER.debug("Failed to activate OpenTelemetry trace context", failure);
            return TraceScope.NOOP;
        }
    }

    /**
     * Serializes {@code context} into immutable lowercase W3C outbound headers suitable for MCP
     * HTTP requests or downstream RPC carriers.
     */
    @Override
    public Map<String, String> injectHeaders(TraceContext context) {
        try {
            if (context == null || context.isEmpty()) {
                return Map.of();
            }
            Map<String, String> input = toCarrier(context);
            TextMapPropagator propagator = resolvePropagator();
            Context extracted = propagator.extract(Context.root(), input, CASE_INSENSITIVE_GETTER);
            Map<String, String> outbound = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : context.attributes().entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (hasText(key) && hasText(value)) {
                    outbound.put(key.toLowerCase(Locale.ROOT), value);
                }
            }
            propagator.inject(extracted, outbound, MAP_SETTER);
            return outbound.isEmpty() ? Map.of() : Map.copyOf(outbound);
        } catch (Throwable failure) {
            LOGGER.debug("Failed to inject OpenTelemetry trace headers", failure);
            return Map.of();
        }
    }

    /**
     * Parses inbound carrier headers case-insensitively through the active W3C propagator,
     * rejecting malformed {@code traceparent} values rather than storing unvalidated headers.
     */
    @Override
    public TraceContext extractHeaders(Map<String, String> headers) {
        try {
            if (headers == null || headers.isEmpty()) {
                return TraceContext.empty();
            }
            TextMapPropagator propagator = resolvePropagator();
            Context extracted = propagator.extract(Context.root(), headers, CASE_INSENSITIVE_GETTER);
            Map<String, String> normalized = new LinkedHashMap<>();
            propagator.inject(extracted, normalized, MAP_SETTER);
            return toTraceContext(normalized, Map.of());
        } catch (Throwable failure) {
            LOGGER.debug("Failed to extract OpenTelemetry trace headers", failure);
            return TraceContext.empty();
        }
    }

    /**
     * Resolves the global propagator when configured, falling back to the standard W3C propagator
     * so standalone tests and apps without a full SDK still round-trip W3C headers cleanly.
     */
    private static TextMapPropagator resolvePropagator() {
        TextMapPropagator configured = GlobalOpenTelemetry.getPropagators().getTextMapPropagator();
        if (configured == null || configured == TextMapPropagator.noop()) {
            return W3CTraceContextPropagator.getInstance();
        }
        return configured;
    }

    /** Converts a {@link TraceContext} into a mutable carrier map for propagator extraction. */
    private static Map<String, String> toCarrier(TraceContext context) {
        Map<String, String> carrier = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : context.attributes().entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue();
            if (hasText(key) && hasText(value)) {
                carrier.put(key.toLowerCase(Locale.ROOT), value);
            }
        }
        if (hasText(context.traceparent())) {
            carrier.put(TRACEPARENT, context.traceparent());
        }
        if (hasText(context.tracestate())) {
            carrier.put(TRACESTATE, context.tracestate());
        }
        return carrier;
    }

    /** Builds an immutable {@link TraceContext} separating W3C trace headers from extra attributes. */
    private static TraceContext toTraceContext(
            Map<String, String> carrier, Map<String, String> fallbackAttributes) {
        String traceparent = carrier.remove(TRACEPARENT);
        String tracestate = carrier.remove(TRACESTATE);
        Map<String, String> attributes = carrier.isEmpty() ? fallbackAttributes : carrier;
        if (!hasText(traceparent) && !hasText(tracestate) && attributes.isEmpty()) {
            return TraceContext.empty();
        }
        return new TraceContext(
                hasText(traceparent) ? traceparent : null,
                hasText(tracestate) ? tracestate : null,
                attributes.isEmpty() ? Map.of() : Map.copyOf(attributes));
    }

    /** Closes an OpenTelemetry context scope without letting restoration failures escape. */
    private static void closeQuietly(Scope scope) {
        if (scope == null) {
            return;
        }
        try {
            scope.close();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to close OpenTelemetry context scope", failure);
        }
    }

    /** Returns whether a string is non-null and contains non-whitespace characters. */
    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
