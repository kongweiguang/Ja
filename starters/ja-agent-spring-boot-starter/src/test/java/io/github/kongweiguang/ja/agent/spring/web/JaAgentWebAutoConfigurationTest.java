/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.web;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.delivery.EventDelivery;
import io.github.kongweiguang.ja.agent.spring.autoconfigure.JaAgentAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Verifies the optional Spring MVC auto-configuration wiring onto core {@link EventDelivery}
 * (SP01, SP03, SP07).
 *
 * @author kongweiguang
 */
class JaAgentWebAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JaAgentAutoConfiguration.class, JaAgentWebAutoConfiguration.class));

    /** Creates one bridge backed by the runtime's shared {@link EventDelivery} bean. */
    @Test
    void createsBridgeWhenMvcAndEventDeliveryAreAvailable() {
        contextRunner
                .withPropertyValues("ja.agent.sse.heartbeat-interval=5s")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(EventDelivery.class);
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

    /** Does not create MVC beans when SseEmitter is absent from the classpath. */
    @Test
    void backsOffWhenSseEmitterIsAbsent() {
        contextRunner.withClassLoader(new FilteredClassLoader(SseEmitter.class)).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(AgentSseBridge.class);
        });
    }

    /** Backs off cleanly when no {@link EventDelivery} bean exists. */
    @Test
    void backsOffWhenEventDeliveryIsAbsent() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JaAgentWebAutoConfiguration.class))
                .run(context -> {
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

    @Configuration(proxyBeanMethods = false)
    static class CustomBridgeConfiguration {
        @Bean
        AgentSseBridge customAgentSseBridge(EventDelivery eventDelivery) {
            return new AgentSseBridge(eventDelivery);
        }
    }
}
