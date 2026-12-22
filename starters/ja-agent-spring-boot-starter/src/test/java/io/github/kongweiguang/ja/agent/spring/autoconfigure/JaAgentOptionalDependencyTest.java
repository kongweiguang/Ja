/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.delivery.wire.AgentEventWireCodec;
import io.github.kongweiguang.ja.agent.observability.JaObservability;
import io.github.kongweiguang.ja.agent.spring.actuator.JaAgentActuatorAutoConfiguration;
import io.github.kongweiguang.ja.agent.spring.actuator.JaAgentHealthIndicator;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.spring.web.AgentSseBridge;
import io.github.kongweiguang.ja.agent.spring.web.JaAgentWebAutoConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Verifies graceful startup when optional observability, Micrometer, and Spring MVC dependencies
 * are absent from the runtime classpath (SP03).
 *
 * @author kongweiguang
 */
class JaAgentOptionalDependencyTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JaAgentAutoConfiguration.class,
                    JaAgentObservabilityAutoConfiguration.class,
                    JaAgentTracingAutoConfiguration.class,
                    JaAgentJdbcStoreAutoConfiguration.class,
                    JaAgentWebAutoConfiguration.class,
                    JaAgentActuatorAutoConfiguration.class));

    /** Loads the runtime and shared delivery beans without observability, OTel, JDBC, MVC, or Actuator. */
    @Test
    void runtimeLoadsWithoutObservabilityMicrometerOrMvc() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(
                        "io.github.kongweiguang.ja.agent.observability.",
                        "io.github.kongweiguang.ja.agent.store.jdbc.",
                        "io.opentelemetry.",
                        "org.springframework.boot.actuate.",
                        JaObservability.class.getName(),
                        MeterRegistry.class.getName(),
                        SseEmitter.class.getName()))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                    assertThat(context).hasSingleBean(JaAgentProperties.class);
                    assertThat(context).hasSingleBean(EventDelivery.class);
                    assertThat(context).hasSingleBean(AgentEventWireCodec.class);
                    assertThat(context.containsBean("jaObservabilityMiddleware")).isFalse();
                    assertThat(context.containsBean("otelExecutionTraceBridge")).isFalse();
                    assertThat(context.containsBean("jdbcAgentStore")).isFalse();
                    assertThat(context.containsBean("agentSseBridge")).isFalse();
                    assertThat(context).doesNotHaveBean(AgentSseBridge.class);
                    assertThat(context).doesNotHaveBean(JaAgentHealthIndicator.class);

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.middlewares()).isEmpty();
                    assertThat(runtime.store()).isNotNull();
                    assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("v1");
                    assertThat(runtime.subRunPolicy().maxDepth()).isEqualTo(2);
                });
    }
}
