/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.observability.otel.OtelExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.trace.TraceContext;
import io.github.kongweiguang.ja.agent.trace.TraceScope;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies conditional {@link OtelExecutionTraceBridge} auto-configuration ({@code OPS-04}).
 *
 * @author kongweiguang
 */
class JaAgentTracingAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JaAgentAutoConfiguration.class,
                    JaAgentTracingAutoConfiguration.class));

    /** Registers OtelExecutionTraceBridge only when tracing is explicitly enabled. */
    @Test
    void registersOtelBridgeWhenTracingEnabled() {
        contextRunner
                .withPropertyValues("ja.agent.observability.tracing-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ExecutionTraceBridge.class);
                    ExecutionTraceBridge bridge = context.getBean(ExecutionTraceBridge.class);
                    assertThat(bridge).isInstanceOf(OtelExecutionTraceBridge.class);
                    assertThat(context.getBean(AgentRuntime.class).traceBridge()).isSameAs(bridge);
                });
    }

    /** Backs off when tracing is disabled or observability is globally disabled. */
    @Test
    void backsOffWhenTracingOrObservabilityDisabled() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(ExecutionTraceBridge.class);
        });

        contextRunner
                .withPropertyValues(
                        "ja.agent.observability.enabled=false",
                        "ja.agent.observability.tracing-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ExecutionTraceBridge.class);
                });
    }

    /** Host ExecutionTraceBridge bean takes precedence over auto-configured OTel bridge. */
    @Test
    void customTraceBridgeTakesPrecedence() {
        contextRunner
                .withUserConfiguration(CustomTraceBridgeConfiguration.class)
                .withPropertyValues("ja.agent.observability.tracing-enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ExecutionTraceBridge.class);
                    ExecutionTraceBridge bridge = context.getBean(ExecutionTraceBridge.class);
                    assertThat(bridge).isSameAs(context.getBean("customTraceBridge"));
                    assertThat(context.getBean(AgentRuntime.class).traceBridge()).isSameAs(bridge);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomTraceBridgeConfiguration {
        @Bean
        ExecutionTraceBridge customTraceBridge() {
            return new ExecutionTraceBridge() {
                @Override
                public TraceContext capture() {
                    return TraceContext.empty();
                }

                @Override
                public TraceScope activate(TraceContext context) {
                    return TraceScope.NOOP;
                }

                @Override
                public Map<String, String> injectHeaders(TraceContext context) {
                    return Map.of();
                }

                @Override
                public TraceContext extractHeaders(Map<String, String> headers) {
                    return TraceContext.empty();
                }
            };
        }
    }
}
