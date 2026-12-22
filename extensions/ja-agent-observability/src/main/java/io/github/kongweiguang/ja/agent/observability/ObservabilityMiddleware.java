/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.observability;

import io.github.kongweiguang.ja.agent.observability.micrometer.RunEventSubscriber;

import io.github.kongweiguang.ja.agent.event.AgentEvent;
import io.github.kongweiguang.ja.agent.middleware.AgentMiddleware;
import io.github.kongweiguang.ja.agent.run.RunKey;
import io.github.kongweiguang.ja.ai.stream.EventSubscriber;
import io.github.kongweiguang.ja.agent.observability.micrometer.MicrometerAgentMetrics;
import io.github.kongweiguang.ja.agent.observability.micrometer.MicrometerAgentObservation;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Non-invasive middleware that supplies one isolated {@link RunEventSubscriber} per observed run.
 *
 * <p>This class intentionally contains zero OpenTelemetry API references so Micrometer-only
 * deployments load cleanly without {@code opentelemetry-api} on the runtime classpath.
 *
 * @author kongweiguang
 */
public final class ObservabilityMiddleware implements AgentMiddleware {
    private static final Logger LOGGER = LoggerFactory.getLogger(ObservabilityMiddleware.class);

    private final MicrometerAgentMetrics metrics;
    private final MicrometerAgentObservation observations;
    private final JaObservabilityOptions options;
    private final LongSupplier nanoClock;
    private final Clock wallClock;

    /** Creates middleware from raw registries using the provided options or secure defaults. */
    public ObservabilityMiddleware(
            MeterRegistry meterRegistry,
            ObservationRegistry observationRegistry,
            JaObservabilityOptions options) {
        this(
                meterRegistry,
                observationRegistry,
                options,
                System::nanoTime,
                Clock.systemUTC());
    }

    /** Creates middleware with injectable clocks for deterministic timing verification. */
    public ObservabilityMiddleware(
            MeterRegistry meterRegistry,
            ObservationRegistry observationRegistry,
            JaObservabilityOptions options,
            LongSupplier nanoClock,
            Clock wallClock) {
        Objects.requireNonNull(meterRegistry, "meterRegistry");
        this.options = options == null ? JaObservabilityOptions.defaults() : options;
        this.metrics = new MicrometerAgentMetrics(meterRegistry, this.options);
        this.observations = new MicrometerAgentObservation(observationRegistry, this.options);
        this.nanoClock = nanoClock == null ? System::nanoTime : nanoClock;
        this.wallClock = wallClock == null ? Clock.systemUTC() : wallClock;
    }

    /**
     * Returns a fresh per-run subscriber for every observed run. Subscribers are stateless across
     * runs, so separate runs can never share gauge transitions or timing state.
     */
    @Override
    public Optional<EventSubscriber<AgentEvent>> observeRun(RunKey runKey) {
        try {
            return Optional.of(new RunEventSubscriber(metrics, observations, nanoClock, wallClock));
        } catch (Throwable failure) {
            LOGGER.debug("Failed to create Ja observability run subscriber", failure);
            return Optional.empty();
        }
    }

    /** Returns the current active run count tracked by the middleware gauges. */
    public long activeRuns() {
        try {
            return metrics.activeRuns();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to read active run count", failure);
            return 0L;
        }
    }

    /** Returns the current waiting-on-suspension run count tracked by the middleware gauges. */
    public long waitingRuns() {
        try {
            return metrics.waitingRuns();
        } catch (Throwable failure) {
            LOGGER.debug("Failed to read waiting run count", failure);
            return 0L;
        }
    }

    /**
     * Seeds the waiting gauge from a store snapshot after process restart. Negative values clamp to
     * zero so the gauge can never become negative.
     */
    public void initializeWaitingRuns(long count) {
        try {
            metrics.initializeWaitingRuns(count);
        } catch (Throwable failure) {
            LOGGER.debug("Failed to initialize waiting run count", failure);
        }
    }

    /** Returns the underlying low-cardinality metrics facade for operational instrumentation. */
    public MicrometerAgentMetrics metrics() {
        return metrics;
    }

    /** Returns the immutable options used by this middleware. */
    public JaObservabilityOptions options() {
        return options;
    }
}
