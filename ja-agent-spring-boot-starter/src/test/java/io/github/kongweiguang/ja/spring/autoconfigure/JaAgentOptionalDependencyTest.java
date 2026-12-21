/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.application.AgentRuntime;
import io.github.kongweiguang.ja.observability.JaObservability;
import io.github.kongweiguang.ja.spring.properties.JaAgentProperties;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Verifies the core starter runtime does not require the optional observability module or
 * Micrometer to be present at runtime.
 *
 * @author kongweiguang
 */
class JaAgentOptionalDependencyTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JaAgentAutoConfiguration.class, JaAgentObservabilityAutoConfiguration.class));

    /** Loads the runtime cleanly when observability and Micrometer classes are absent. */
    @Test
    void runtimeLoadsWithoutObservabilityOrMicrometer() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(
                        JaObservability.class, MeterRegistry.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                    assertThat(context).hasSingleBean(JaAgentProperties.class);
                    assertThat(context.containsBean("jaObservabilityMiddleware")).isFalse();
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.middlewares()).isEmpty();
                    assertThat(runtime.approvalPolicy().policyRevision()).isEqualTo("v1");
                    assertThat(runtime.subRunPolicy().maxDepth()).isEqualTo(2);
                });
    }
}
