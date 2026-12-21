/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.spring.web;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Verifies the optional MVC auto-configuration independently of the core runtime configuration.
 *
 * @author kongweiguang
 */
class JaAgentWebAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JaAgentWebAutoConfiguration.class));

    /** Creates one bridge when Spring MVC is present and the feature is enabled. */
    @Test
    void createsBridgeWhenMvcIsAvailable() {
        contextRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AgentSseBridge.class);
        });
    }

    /** Honors the same feature switch as the core auto-configuration. */
    @Test
    void backsOffWhenAgentIsDisabled() {
        contextRunner.withPropertyValues("ja.agent.enabled=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(AgentSseBridge.class);
        });
    }

    /** Does not load or create MVC-specific beans when SseEmitter is absent. */
    @Test
    void backsOffWhenSseEmitterIsAbsent() {
        contextRunner.withClassLoader(new FilteredClassLoader(SseEmitter.class)).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(AgentSseBridge.class);
        });
    }

    /** Allows an application to replace the bridge without duplicate beans. */
    @Test
    void customBridgeTakesPrecedence() {
        contextRunner.withUserConfiguration(CustomBridgeConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(AgentSseBridge.class);
            assertThat(context.getBean(AgentSseBridge.class))
                    .isSameAs(context.getBean("customAgentSseBridge"));
        });
    }

    /** Supplies a host-owned bridge. */
    @Configuration(proxyBeanMethods = false)
    static class CustomBridgeConfiguration {
        /** Creates the custom bridge. */
        @Bean
        AgentSseBridge customAgentSseBridge() {
            return new AgentSseBridge();
        }
    }
}
