/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.autoconfigure;

import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentSchema;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

/**
 * Optional Spring Boot auto-configuration wiring {@link JdbcAgentStore} when
 * {@code ja.agent.store.type=jdbc}.
 *
 * <p>Isolated behind {@link ConditionalOnClass} so applications omitting {@code ja-agent-store-jdbc}
 * carry zero JDBC linkage overhead. Missing {@link DataSource} beans and uninitialized schemas
 * (when {@code auto-install-schema=false}) fail fast with actionable diagnostics.
 *
 * @author kongweiguang
 */
@AutoConfiguration(
        before = JaAgentAutoConfiguration.class,
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration")
@ConditionalOnClass(name = {
    "javax.sql.DataSource",
    "io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore",
    "io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentSchema"
})
@EnableConfigurationProperties(JaAgentProperties.class)
@Conditional(JaAgentJdbcStoreAutoConfiguration.JdbcStoreEnabledCondition.class)
public class JaAgentJdbcStoreAutoConfiguration {
    /**
     * Installs or verifies the Ja 1.0 schema and creates the durable {@link JdbcAgentStore} unless
     * the host already declared a custom {@link AgentStore} bean.
     */
    @Bean
    @ConditionalOnMissingBean(AgentStore.class)
    public AgentStore jdbcAgentStore(
            ObjectProvider<DataSource> dataSourceProvider,
            JaAgentProperties properties,
            ObjectProvider<Clock> clockProvider) {
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            throw new IllegalStateException(
                    "ja.agent.store.type=jdbc requires a javax.sql.DataSource bean");
        }
        if (properties.getStore().isAutoInstallSchema()) {
            JdbcAgentSchema.install(dataSource);
        } else {
            JdbcAgentSchema.verify(dataSource);
        }
        Clock effectiveClock = clockProvider.getIfAvailable(Clock::systemUTC);
        return new JdbcAgentStore(dataSource, new JacksonJsonCodec(), effectiveClock);
    }

    /**
     * Activates only when both the global agent switch is enabled and {@code store.type=jdbc}.
     *
     * @author kongweiguang
     */
    static final class JdbcStoreEnabledCondition extends AllNestedConditions {
        JdbcStoreEnabledCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "ja.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class AgentEnabled {
        }

        @ConditionalOnProperty(prefix = "ja.agent.store", name = "type", havingValue = "jdbc")
        static class StoreTypeJdbc {
        }
    }
}
