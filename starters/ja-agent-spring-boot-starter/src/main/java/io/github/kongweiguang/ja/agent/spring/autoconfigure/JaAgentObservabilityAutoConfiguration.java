/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.observability.JaObservability;
import io.github.kongweiguang.ja.agent.observability.JaObservabilityOptions;
import io.github.kongweiguang.ja.agent.observability.ObservabilityMiddleware;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * Optional Spring Boot auto-configuration for Ja Agent observability middleware.
 *
 * <p>Loads only when both {@code ja-agent-observability} and Micrometer's {@link MeterRegistry}
 * are on the classpath and a registry bean is present. Missing {@link ObservationRegistry} degrades
 * cleanly to metrics-only mode, and disabling either {@code ja.agent.enabled} or
 * {@code ja.agent.observability.enabled} backs off uniformly.
 *
 * @author kongweiguang
 */
@AutoConfiguration(
        before = JaAgentAutoConfiguration.class,
        afterName = {
            "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
            "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
            "org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration"
        })
@ConditionalOnClass({JaObservability.class, MeterRegistry.class})
@ConditionalOnBean(MeterRegistry.class)
@EnableConfigurationProperties(JaAgentProperties.class)
@Conditional(JaAgentObservabilityAutoConfiguration.EnabledCondition.class)
public class JaAgentObservabilityAutoConfiguration {
    /**
     * Creates fail-safe metrics and optional tracing middleware from bound observability settings.
     *
     * <p>Any host-provided {@link ObservabilityMiddleware} bean takes precedence cleanly.
     */
    @Bean
    @ConditionalOnMissingBean(ObservabilityMiddleware.class)
    public ObservabilityMiddleware jaObservabilityMiddleware(
            MeterRegistry meterRegistry,
            ObjectProvider<ObservationRegistry> observationRegistry,
            JaAgentProperties properties) {
        JaAgentProperties.ObservabilityProperties observability = properties.getObservability();
        JaObservabilityOptions options = JaObservabilityOptions.builder()
                .metricsEnabled(observability.isMetricsEnabled())
                .tracingEnabled(observability.isTracingEnabled())
                .histogramEnabled(observability.isHistogramEnabled())
                .allowedProviders(observability.getAllowedProviders())
                .allowedModels(observability.getAllowedModels())
                .allowedToolNames(observability.getAllowedToolNames())
                .build();
        ObservationRegistry registry =
                observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP);
        return JaObservability.create(meterRegistry, registry, options);
    }

    /**
     * Exposes the middleware's low-cardinality {@link OperationalMetrics} facade so core runtime
     * instrumentation records lease failures, recovery scans, admission waits, and live resource
     * gauges without making Micrometer a required dependency.
     */
    @Bean
    @ConditionalOnMissingBean(OperationalMetrics.class)
    public OperationalMetrics jaOperationalMetrics(ObservabilityMiddleware middleware) {
        return middleware.metrics();
    }

    /**
     * Requires both the global agent switch and the observability switch to remain enabled.
     *
     * @author kongweiguang
     */
    static final class EnabledCondition extends AllNestedConditions {
        EnabledCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "ja.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class AgentEnabled {
        }

        @ConditionalOnProperty(
                prefix = "ja.agent.observability",
                name = "enabled",
                havingValue = "true",
                matchIfMissing = true)
        static class ObservabilityEnabled {
        }
    }
}
