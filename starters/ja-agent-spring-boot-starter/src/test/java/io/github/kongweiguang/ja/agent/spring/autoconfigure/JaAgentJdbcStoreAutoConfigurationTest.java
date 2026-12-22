/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Verifies optional JDBC store auto-configuration, tri-state {@code autoRecovery}, fail-fast
 * missing {@link DataSource} handling, and custom bean precedence ({@code OPS-03, OPS-05}).
 *
 * @author kongweiguang
 */
class JaAgentJdbcStoreAutoConfigurationTest {
    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    JaAgentJdbcStoreAutoConfiguration.class,
                    JaAgentAutoConfiguration.class));

    /** Fails fast when {@code store.type=jdbc} is requested without a {@link DataSource} bean. */
    @Test
    void failsFastWhenDataSourceMissing() {
        contextRunner
                .withPropertyValues("ja.agent.store.type=jdbc")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasStackTraceContaining("javax.sql.DataSource");
                });
    }

    /** Installs schema when opted in, creates JdbcAgentStore, and defaults autoRecovery to true. */
    @Test
    void installsSchemaCreatesJdbcStoreAndDefaultsAutoRecoveryTrue() {
        contextRunner
                .withUserConfiguration(H2DataSourceConfiguration.class)
                .withPropertyValues(
                        "ja.agent.store.type=jdbc",
                        "ja.agent.store.auto-install-schema=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentStore.class);
                    assertThat(context.getBean(AgentStore.class)).isInstanceOf(JdbcAgentStore.class);
                    JaAgentProperties props = context.getBean(JaAgentProperties.class);
                    assertThat(props.getAutoRecovery()).isNull();
                    assertThat(props.resolveAutoRecovery()).isTrue();
                    assertThat(context.getBean(AgentRuntime.class).autoRecovery()).isTrue();
                });
    }

    /** Explicit {@code auto-recovery=false} overrides the JDBC default of {@code true}. */
    @Test
    void explicitAutoRecoveryFalseWinsOverJdbcDefault() {
        contextRunner
                .withUserConfiguration(H2DataSourceConfiguration.class)
                .withPropertyValues(
                        "ja.agent.store.type=jdbc",
                        "ja.agent.store.auto-install-schema=true",
                        "ja.agent.auto-recovery=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(AgentRuntime.class).autoRecovery()).isFalse();
                });
    }

    /** Fails fast when {@code auto-install-schema=false} (default) points at an empty database. */
    @Test
    void verifiesSchemaAndFailsFastOnEmptyDatabaseByDefault() {
        contextRunner
                .withUserConfiguration(H2DataSourceConfiguration.class)
                .withPropertyValues("ja.agent.store.type=jdbc")
                .run(context -> assertThat(context).hasFailed());
    }

    /** Host-defined AgentStore bean wins even when {@code store.type=jdbc} without DataSource. */
    @Test
    void customAgentStoreWinsPrecedence() {
        contextRunner
                .withUserConfiguration(CustomAgentStoreConfiguration.class)
                .withPropertyValues("ja.agent.store.type=jdbc")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentStore.class);
                    assertThat(context.getBean(AgentStore.class))
                            .isSameAs(context.getBean("customAgentStore"));
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class H2DataSourceConfiguration {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:ja_spring_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomAgentStoreConfiguration {
        @Bean
        AgentStore customAgentStore() {
            return new InMemoryAgentStore();
        }
    }
}
