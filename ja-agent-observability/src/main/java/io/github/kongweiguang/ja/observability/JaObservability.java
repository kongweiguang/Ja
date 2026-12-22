/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.domain.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.util.Objects;

/**
 * Public entry point for wiring Micrometer metrics, Observation tracing, and optional
 * OpenTelemetry W3C trace propagation into Ja Agent runtimes.
 *
 * @author kongweiguang
 */
public final class JaObservability {
    private static final String OTEL_API_CLASS = "io.opentelemetry.api.GlobalOpenTelemetry";
    private static final String OTEL_BRIDGE_CLASS =
            "io.github.kongweiguang.ja.observability.infrastructure.OtelExecutionTraceBridge";

    /** Prevents instantiation of this factory. */
    private JaObservability() {
    }

    /** Returns a metrics-only middleware using the secure default options. */
    public static AgentMiddleware middleware(MeterRegistry meterRegistry) {
        return middleware(meterRegistry, ObservationRegistry.NOOP, JaObservabilityOptions.defaults());
    }

    /**
     * Returns a middleware configured with explicit registries and options.
     *
     * <p>A null {@code observationRegistry} degrades to metrics-only behavior and a null {@code
     * options} uses {@link JaObservabilityOptions#defaults()}.
     */
    public static AgentMiddleware middleware(
            MeterRegistry meterRegistry,
            ObservationRegistry observationRegistry,
            JaObservabilityOptions options) {
        return create(meterRegistry, observationRegistry, options);
    }

    /**
     * Creates the concrete middleware exposing active/waiting gauge accessors and restart snapshot
     * seeding in addition to the standard {@link AgentMiddleware} contract.
     */
    public static ObservabilityMiddleware create(
            MeterRegistry meterRegistry,
            ObservationRegistry observationRegistry,
            JaObservabilityOptions options) {
        Objects.requireNonNull(meterRegistry, "meterRegistry");
        JaObservabilityOptions effective =
                options == null ? JaObservabilityOptions.defaults() : options;
        return new ObservabilityMiddleware(meterRegistry, observationRegistry, effective);
    }

    /**
     * Returns an OpenTelemetry-backed {@link ExecutionTraceBridge} when {@code opentelemetry-api}
     * is present at runtime, or {@link ExecutionTraceBridge#noop()} otherwise.
     *
     * <p>Loading is guarded with {@link Class#forName(String, boolean, ClassLoader)} so
     * Micrometer-only applications never encounter {@link NoClassDefFoundError} when the optional
     * OpenTelemetry dependency is absent.
     */
    public static ExecutionTraceBridge otelTraceBridge() {
        try {
            ClassLoader classLoader = JaObservability.class.getClassLoader();
            Class.forName(OTEL_API_CLASS, false, classLoader);
            Class<?> bridgeClass = Class.forName(OTEL_BRIDGE_CLASS, true, classLoader);
            Object instance = bridgeClass.getDeclaredConstructor().newInstance();
            if (instance instanceof ExecutionTraceBridge bridge) {
                return bridge;
            }
            return ExecutionTraceBridge.noop();
        } catch (LinkageError | ReflectiveOperationException | RuntimeException unavailable) {
            return ExecutionTraceBridge.noop();
        }
    }
}
