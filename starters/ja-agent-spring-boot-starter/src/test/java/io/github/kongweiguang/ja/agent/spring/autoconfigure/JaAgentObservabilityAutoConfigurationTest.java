/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.observability.JaObservability;
import io.github.kongweiguang.ja.agent.observability.JaObservabilityOptions;
import io.github.kongweiguang.ja.agent.observability.ObservabilityMiddleware;
import io.github.kongweiguang.ja.agent.trace.OperationalMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies condition-driven observability middleware auto-configuration and runtime composition.
 *
 * @author kongweiguang
 */
class JaAgentObservabilityAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JaAgentAutoConfiguration.class, JaAgentObservabilityAutoConfiguration.class));

    /** Activates with a MeterRegistry, binds properties, and wires middleware into the runtime. */
    @Test
    void activatesWithMeterRegistryAndWiresMiddlewareIntoRuntime() {
        contextRunner
                .withUserConfiguration(MeterRegistryConfiguration.class)
                .withPropertyValues(
                        "ja.agent.observability.metrics-enabled=false",
                        "ja.agent.observability.tracing-enabled=true",
                        "ja.agent.observability.histogram-enabled=true",
                        "ja.agent.observability.allowed-providers=openai,custom-provider",
                        "ja.agent.observability.allowed-models=gpt-4.1-mini",
                        "ja.agent.observability.allowed-tool-names=delegate_subtask,calculate")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ObservabilityMiddleware.class);
                    assertThat(context).hasSingleBean(OperationalMetrics.class);
                    assertThat(context).doesNotHaveBean(ObservationRegistry.class);
                    ObservabilityMiddleware middleware =
                            context.getBean(ObservabilityMiddleware.class);
                    assertThat(context.getBean(OperationalMetrics.class))
                            .isSameAs(middleware.metrics());
                    JaObservabilityOptions options = middleware.options();
                    assertThat(options.metricsEnabled()).isFalse();
                    assertThat(options.tracingEnabled()).isTrue();
                    assertThat(options.histogramEnabled()).isTrue();
                    assertThat(options.allowedProviders())
                            .containsExactlyInAnyOrder("openai", "custom-provider");
                    assertThat(options.allowedModels()).containsExactly("gpt-4.1-mini");
                    assertThat(options.allowedToolNames())
                            .containsExactlyInAnyOrder("delegate_subtask", "calculate");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.middlewares()).contains(middleware);
                    assertThat(runtime.approvalPolicy().timeout()).isEqualTo(Duration.ofHours(24L));
                    assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("v1");
                    assertThat(runtime.subRunPolicy().maxDepth()).isEqualTo(2);
                    assertThat(runtime.subRunPolicy().maxConcurrentChildren()).isEqualTo(4);
                    assertThat(runtime.subtaskToolEnabled()).isFalse();
                });
    }

    /** Backs off when either the global agent switch or observability switch is disabled. */
    @Test
    void backsOffWhenAgentOrObservabilityIsDisabled() {
        contextRunner
                .withUserConfiguration(MeterRegistryConfiguration.class)
                .withPropertyValues("ja.agent.observability.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ObservabilityMiddleware.class);
                    assertThat(context).doesNotHaveBean(OperationalMetrics.class);
                    assertThat(context.getBean(AgentRuntime.class).middlewares())
                            .noneMatch(ObservabilityMiddleware.class::isInstance);
                });

        contextRunner
                .withUserConfiguration(MeterRegistryConfiguration.class)
                .withPropertyValues("ja.agent.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ObservabilityMiddleware.class);
                    assertThat(context).doesNotHaveBean(AgentRuntime.class);
                });
    }

    /** Backs off when no host MeterRegistry bean is available. */
    @Test
    void backsOffWhenMeterRegistryIsAbsent() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ObservabilityMiddleware.class);
            assertThat(context.getBean(AgentRuntime.class).middlewares())
                    .noneMatch(ObservabilityMiddleware.class::isInstance);
        });
    }

    /** Allows a host-defined ObservabilityMiddleware bean to replace the auto-configured one. */
    @Test
    void customMiddlewareTakesPrecedence() {
        contextRunner
                .withUserConfiguration(CustomMiddlewareConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ObservabilityMiddleware.class);
                    assertThat(context).hasSingleBean(OperationalMetrics.class);
                    assertThat(context).hasSingleBean(MeterRegistry.class);
                    ObservabilityMiddleware middleware =
                            context.getBean(ObservabilityMiddleware.class);
                    assertThat(context.getBean(OperationalMetrics.class))
                            .isSameAs(middleware.metrics());
                    assertThat(middleware)
                            .isSameAs(context.getBean("customObservabilityMiddleware"));
                    assertThat(middleware.options().metricsEnabled()).isFalse();
                    assertThat(context.getBean(AgentRuntime.class).middlewares())
                            .contains(middleware);
                });
    }

    /** Allows a host-defined OperationalMetrics bean to override the middleware adapter. */
    @Test
    void customOperationalMetricsTakesPrecedence() {
        OperationalMetrics customMetrics = new OperationalMetrics() {
        };
        contextRunner
                .withUserConfiguration(MeterRegistryConfiguration.class)
                .withBean(OperationalMetrics.class, () -> customMetrics)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ObservabilityMiddleware.class);
                    assertThat(context).hasSingleBean(OperationalMetrics.class);
                    assertThat(context.getBean(OperationalMetrics.class)).isSameAs(customMetrics);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class MeterRegistryConfiguration {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomMiddlewareConfiguration {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ObservabilityMiddleware customObservabilityMiddleware(MeterRegistry meterRegistry) {
            return JaObservability.create(
                    meterRegistry,
                    ObservationRegistry.NOOP,
                    JaObservabilityOptions.builder().metricsEnabled(false).build());
        }
    }
}
