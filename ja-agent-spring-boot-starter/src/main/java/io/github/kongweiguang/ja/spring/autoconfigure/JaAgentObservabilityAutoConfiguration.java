/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import io.github.kongweiguang.ja.observability.JaObservability;
import io.github.kongweiguang.ja.observability.JaObservabilityOptions;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Optional Spring Boot auto-configuration for Ja Agent observability middleware.
 *
 * <p>This configuration loads only when both the optional observability module and Micrometer's
 * {@link MeterRegistry} are present, and a host application has actually contributed a registry
 * bean. The middleware is exposed as an ordinary {@code AgentMiddleware} bean so the runtime
 * composition root picks it up without a hard dependency on observability classes. A missing
 * {@link ObservationRegistry} degrades cleanly to metrics-only behavior.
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
@ConditionalOnProperty(
        prefix = "ja.agent.observability",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true)
public class JaAgentObservabilityAutoConfiguration {
    /**
     * Creates metrics and optional tracing middleware from bound observability properties.
     *
     * <p>The middleware itself is fail-safe and isolates registry failures, so this bean remains
     * strictly optional: any host-provided {@link ObservabilityMiddleware} suppresses it.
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
}
