/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import io.github.kongweiguang.ja.agent.observability.JaObservability;
import io.github.kongweiguang.ja.agent.observability.JaObservabilityOptions;
import io.github.kongweiguang.ja.agent.observability.ObservabilityMiddleware;
import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.noear.solon.core.AppContext;

/**
 * Optional Solon auto-configuration for Ja Agent observability middleware.
 *
 * <p>Isolated in its own class so the JVM never verifies or loads observability or Micrometer
 * types unless {@link JaAgentAutoConfiguration} confirms they are present on the container
 * classloader. A missing {@link ObservationRegistry} degrades cleanly to metrics-only behavior.
 *
 * @author kongweiguang
 */
public final class JaAgentObservabilityAutoConfiguration {
    private JaAgentObservabilityAutoConfiguration() {
    }

    /**
     * Registers {@link ObservabilityMiddleware} when enabled and a host {@link MeterRegistry} bean
     * is present, backing off if the application already registered its own middleware bean.
     *
     * @param context Solon application context
     * @param properties bound Ja agent properties
     */
    public static void registerIfApplicable(AppContext context, JaAgentProperties properties) {
        JaAgentProperties.ObservabilityProperties observability = properties.getObservability();
        if (!observability.isEnabled()) {
            return;
        }
        ObservabilityMiddleware middleware = context.getBean(ObservabilityMiddleware.class);
        if (middleware == null) {
            if (!context.hasWrap(MeterRegistry.class)) {
                return;
            }
            MeterRegistry meterRegistry = context.getBean(MeterRegistry.class);
            ObservationRegistry observationRegistry = context.hasWrap(ObservationRegistry.class)
                    ? context.getBean(ObservationRegistry.class)
                    : ObservationRegistry.NOOP;
            JaObservabilityOptions options = JaObservabilityOptions.builder()
                    .metricsEnabled(observability.isMetricsEnabled())
                    .tracingEnabled(observability.isTracingEnabled())
                    .histogramEnabled(observability.isHistogramEnabled())
                    .allowedProviders(observability.getAllowedProviders())
                    .allowedModels(observability.getAllowedModels())
                    .allowedToolNames(observability.getAllowedToolNames())
                    .build();
            middleware = JaObservability.create(meterRegistry, observationRegistry, options);
            context.wrapAndPut(ObservabilityMiddleware.class, middleware);
        }
        if (!context.hasWrap(OperationalMetrics.class)) {
            context.wrapAndPut(OperationalMetrics.class, middleware.metrics());
        }
    }
}
