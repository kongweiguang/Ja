/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.observability.JaObservability;
import io.github.kongweiguang.ja.observability.JaObservabilityOptions;
import io.github.kongweiguang.ja.observability.application.ObservabilityMiddleware;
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
                    assertThat(context).doesNotHaveBean(ObservationRegistry.class);
                    ObservabilityMiddleware middleware =
                            context.getBean(ObservabilityMiddleware.class);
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
                    assertThat(runtime.approvalPolicy().timeout()).isEqualTo(Duration.ofHours(24));
                    assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("v1");
                    assertThat(runtime.subRunPolicy().maxDepth()).isEqualTo(2);
                    assertThat(runtime.subRunPolicy().maxConcurrentChildren()).isEqualTo(4);
                    assertThat(runtime.subtaskToolEnabled()).isFalse();
                });
    }

    /** Backs off when the observability feature switch is disabled. */
    @Test
    void backsOffWhenObservabilityIsDisabled() {
        contextRunner
                .withUserConfiguration(MeterRegistryConfiguration.class)
                .withPropertyValues("ja.agent.observability.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ObservabilityMiddleware.class);
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.middlewares())
                            .noneMatch(ObservabilityMiddleware.class::isInstance);
                });
    }

    /** Backs off when no host MeterRegistry bean is available. */
    @Test
    void backsOffWhenMeterRegistryIsAbsent() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ObservabilityMiddleware.class);
            AgentRuntime runtime = context.getBean(AgentRuntime.class);
            assertThat(runtime.middlewares())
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
                    assertThat(context).hasSingleBean(MeterRegistry.class);
                    ObservabilityMiddleware middleware =
                            context.getBean(ObservabilityMiddleware.class);
                    assertThat(middleware)
                            .isSameAs(context.getBean("customObservabilityMiddleware"));
                    assertThat(middleware.options().metricsEnabled()).isFalse();
                    assertThat(context.getBean(AgentRuntime.class).middlewares())
                            .contains(middleware);
                });
    }

    /** Provides a real in-memory Micrometer registry for the test context. */
    @Configuration(proxyBeanMethods = false)
    static class MeterRegistryConfiguration {
        /** Creates the registry bean used by the auto-configuration condition. */
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }
    }

    /** Provides both a registry and a host-owned observability middleware. */
    @Configuration(proxyBeanMethods = false)
    static class CustomMiddlewareConfiguration {
        /** Creates the registry bean. */
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        /** Creates a deliberately distinguishable custom middleware. */
        @Bean
        ObservabilityMiddleware customObservabilityMiddleware(MeterRegistry meterRegistry) {
            return JaObservability.create(
                    meterRegistry,
                    ObservationRegistry.NOOP,
                    JaObservabilityOptions.builder().metricsEnabled(false).build());
        }
    }
}
