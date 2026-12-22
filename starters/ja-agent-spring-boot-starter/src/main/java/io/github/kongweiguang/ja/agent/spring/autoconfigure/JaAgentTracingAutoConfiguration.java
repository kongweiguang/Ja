/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.observability.otel.OtelExecutionTraceBridge;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.trace.ExecutionTraceBridge;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * Optional Spring Boot auto-configuration registering {@link OtelExecutionTraceBridge} when
 * OpenTelemetry API is present and tracing is explicitly enabled.
 *
 * <p>Isolated from {@link JaAgentObservabilityAutoConfiguration} so trace propagation works both
 * with and without a Micrometer {@code MeterRegistry} bean, while never touching OpenTelemetry
 * classes when {@code opentelemetry-api} is absent.
 *
 * @author kongweiguang
 */
@AutoConfiguration(before = JaAgentAutoConfiguration.class)
@ConditionalOnClass(name = {
    "io.opentelemetry.api.GlobalOpenTelemetry",
    "io.github.kongweiguang.ja.agent.observability.otel.OtelExecutionTraceBridge"
})
@EnableConfigurationProperties(JaAgentProperties.class)
@Conditional(JaAgentTracingAutoConfiguration.TracingEnabledCondition.class)
public class JaAgentTracingAutoConfiguration {
    /**
     * Registers the stateless W3C OpenTelemetry trace bridge unless the host supplies its own
     * {@link ExecutionTraceBridge} bean.
     */
    @Bean
    @ConditionalOnMissingBean(ExecutionTraceBridge.class)
    public ExecutionTraceBridge otelExecutionTraceBridge() {
        return OtelExecutionTraceBridge.create();
    }

    /**
     * Requires the global agent switch, the observability switch, and explicit tracing opt-in to
     * all be enabled.
     *
     * @author kongweiguang
     */
    static final class TracingEnabledCondition extends AllNestedConditions {
        TracingEnabledCondition() {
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

        @ConditionalOnProperty(
                prefix = "ja.agent.observability",
                name = "tracing-enabled",
                havingValue = "true",
                matchIfMissing = false)
        static class TracingEnabled {
        }
    }
}
