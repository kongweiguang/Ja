/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.solon.JaAgentSolonPlugin;
import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore;
import io.github.kongweiguang.ja.agent.store.local.InMemoryAgentStore;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.noear.solon.core.AppContext;
import org.noear.solon.core.Props;

/**
 * Verifies optional JDBC store auto-configuration, tri-state {@code autoRecovery}, fail-fast
 * missing {@link DataSource} handling, and custom bean precedence in Solon ({@code OPS-03, OPS-05}).
 *
 * @author kongweiguang
 */
class JaAgentJdbcStoreAutoConfigurationTest {
    /** Fails fast when {@code store.type=jdbc} is requested without a {@link DataSource} bean. */
    @Test
    void failsFastWhenDataSourceMissing() {
        Props props = new Props();
        props.setProperty("ja.agent.store.type", "jdbc");
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        try {
            assertThatThrownBy(ctx::start)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("javax.sql.DataSource");
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Installs schema when opted in, creates JdbcAgentStore, and defaults autoRecovery to true. */
    @Test
    void installsSchemaCreatesJdbcStoreAndDefaultsAutoRecoveryTrue() {
        Props props = new Props();
        props.setProperty("ja.agent.store.type", "jdbc");
        props.setProperty("ja.agent.store.auto-install-schema", "true");
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(DataSource.class, newH2DataSource());
        ctx.start();
        try {
            assertThat(ctx.getBean(AgentStore.class)).isInstanceOf(JdbcAgentStore.class);
            JaAgentProperties bound = ctx.getBean(JaAgentProperties.class);
            assertThat(bound.getAutoRecovery()).isNull();
            assertThat(bound.resolveAutoRecovery()).isTrue();
            assertThat(ctx.getBean(AgentRuntime.class).autoRecovery()).isTrue();
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Explicit {@code auto-recovery=false} overrides the JDBC default of {@code true}. */
    @Test
    void explicitAutoRecoveryFalseWinsOverJdbcDefault() {
        Props props = new Props();
        props.setProperty("ja.agent.store.type", "jdbc");
        props.setProperty("ja.agent.store.auto-install-schema", "true");
        props.setProperty("ja.agent.auto-recovery", "false");
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(DataSource.class, newH2DataSource());
        ctx.start();
        try {
            assertThat(ctx.getBean(AgentRuntime.class).autoRecovery()).isFalse();
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    /** Host-defined AgentStore bean wins even when {@code store.type=jdbc} without DataSource. */
    @Test
    void customAgentStoreWinsPrecedence() {
        AgentStore custom = new InMemoryAgentStore();
        Props props = new Props();
        props.setProperty("ja.agent.store.type", "jdbc");
        AppContext ctx = new AppContext(props);
        JaAgentSolonPlugin plugin = new JaAgentSolonPlugin();
        plugin.start(ctx);
        ctx.wrapAndPut(AgentStore.class, custom);
        ctx.start();
        try {
            assertThat(ctx.getBean(AgentStore.class)).isSameAs(custom);
        } finally {
            ctx.stop();
            plugin.stop();
        }
    }

    private static DataSource newH2DataSource() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:ja_solon_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }
}
