/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.observability;

import io.github.kongweiguang.ja.agent.domain.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.util.Objects;

/**
 * Public entry point for wiring Micrometer metrics and Observation tracing into Ja Agent runtimes.
 *
 * @author kongweiguang
 */
public final class JaObservability {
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
}
