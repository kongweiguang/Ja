/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.actuator;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.run.RuntimeState;
import io.github.kongweiguang.ja.agent.spring.autoconfigure.JaAgentAutoConfiguration;
import io.github.kongweiguang.ja.agent.spring.autoconfigure.JaAgentJdbcStoreAutoConfiguration;
import io.github.kongweiguang.ja.ai.model.ModelRef;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies {@link JaAgentHealthIndicator} maps runtime lifecycle states and optional JDBC schema
 * probes accurately without invoking any LLM provider ({@code OPS-05}).
 *
 * @author kongweiguang
 */
class JaAgentHealthIndicatorTest {
    /** Reports UP while RUNNING and OUT_OF_SERVICE after DRAINING or CLOSED. */
    @Test
    void reportsUpForRunningAndOutOfServiceForDrainingAndClosed() {
        AgentRuntime runtime = AgentRuntime.builder()
                .model(ModelRef.mock("health-model"))
                .build();
        JaAgentHealthIndicator indicator = new JaAgentHealthIndicator(runtime, "MEMORY", false);

        Health running = indicator.health();
        assertThat(running.getStatus()).isEqualTo(Status.UP);
        assertThat(running.getDetails())
                .containsEntry("runtimeState", RuntimeState.RUNNING.name())
                .containsEntry("activeRuns", 0)
                .containsEntry("activeTools", 0)
                .containsEntry("storeType", "MEMORY")
                .containsEntry("autoRecovery", false);

        runtime.drain(Duration.ofSeconds(1L));
        Health draining = indicator.health();
        assertThat(draining.getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        assertThat(draining.getDetails())
                .containsEntry("runtimeState", RuntimeState.DRAINING.name());

        runtime.close();
        Health closed = indicator.health();
        assertThat(closed.getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        assertThat(closed.getDetails())
                .containsEntry("runtimeState", RuntimeState.CLOSED.name());
    }

    /** Reflects hot-swapped runtime instances instead of remaining stuck on a closed reference. */
    @Test
    void supplierConstructorReflectsSwappedRuntimeState() {
        AgentRuntime first = AgentRuntime.builder()
                .model(ModelRef.mock("health-model-1"))
                .build();
        AgentRuntime second = AgentRuntime.builder()
                .model(ModelRef.mock("health-model-2"))
                .build();
        AtomicReference<AgentRuntime> holder = new AtomicReference<>(first);
        JaAgentHealthIndicator indicator = new JaAgentHealthIndicator(holder::get, "MEMORY", false);
        try {
            assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);

            first.close();
            assertThat(indicator.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);

            holder.set(second);
            Health swapped = indicator.health();
            assertThat(swapped.getStatus()).isEqualTo(Status.UP);
            assertThat(swapped.getDetails())
                    .containsEntry("runtimeState", RuntimeState.RUNNING.name());

            holder.set(null);
            Health missing = indicator.health();
            assertThat(missing.getStatus()).isEqualTo(Status.DOWN);
            assertThat(missing.getDetails()).containsEntry("runtimeState", "UNAVAILABLE");
        } finally {
            first.close();
            second.close();
        }
    }

    /** Auto-configures the indicator with lightweight JDBC store and schema status when JDBC is active. */
    @Test
    void reportsJdbcStoreAndSchemaStatusViaAutoConfiguration() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        JaAgentJdbcStoreAutoConfiguration.class,
                        JaAgentAutoConfiguration.class,
                        JaAgentActuatorAutoConfiguration.class))
                .withUserConfiguration(H2DataSourceConfiguration.class)
                .withPropertyValues(
                        "ja.agent.store.type=jdbc",
                        "ja.agent.store.auto-install-schema=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(JaAgentHealthIndicator.class);
                    Health health = context.getBean(JaAgentHealthIndicator.class).health();
                    assertThat(health.getStatus()).isEqualTo(Status.UP);
                    assertThat(health.getDetails())
                            .containsEntry("runtimeState", "RUNNING")
                            .containsEntry("storeType", "JDBC")
                            .containsEntry("autoRecovery", true)
                            .containsEntry("store", "UP")
                            .containsEntry("schema", "OK")
                            .containsEntry("schemaVersion", 1);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class H2DataSourceConfiguration {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:ja_health_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }
}
