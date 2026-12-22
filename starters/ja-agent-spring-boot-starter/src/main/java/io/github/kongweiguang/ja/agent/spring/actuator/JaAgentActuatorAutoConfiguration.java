/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.actuator;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.spring.autoconfigure.JaAgentAutoConfiguration;
import io.github.kongweiguang.ja.agent.spring.autoconfigure.JaAgentJdbcStoreAutoConfiguration;
import io.github.kongweiguang.ja.agent.spring.properties.JaAgentProperties;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Optional Spring Boot Actuator auto-configuration exposing {@link JaAgentHealthIndicator}.
 *
 * <p>Isolated behind {@link ConditionalOnClass} so non-Actuator applications carry zero Actuator
 * linkage overhead.
 *
 * @author kongweiguang
 */
@AutoConfiguration(after = {JaAgentAutoConfiguration.class, JaAgentJdbcStoreAutoConfiguration.class})
@ConditionalOnClass(name = "org.springframework.boot.actuate.health.HealthIndicator")
@ConditionalOnBean(AgentRuntime.class)
@ConditionalOnProperty(prefix = "ja.agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class JaAgentActuatorAutoConfiguration {
    private static final String JDBC_STORE_CLASS_NAME =
            "io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore";

    /**
     * Registers {@link JaAgentHealthIndicator} reporting local runtime state and optional JDBC
     * store/schema status without making remote LLM calls.
     */
    @Bean
    @ConditionalOnMissingBean(JaAgentHealthIndicator.class)
    public JaAgentHealthIndicator jaAgentHealthIndicator(
            AgentRuntime runtime,
            ObjectProvider<JaAgentProperties> propertiesProvider,
            ObjectProvider<DataSource> dataSourceProvider) {
        JaAgentProperties properties = propertiesProvider.getIfAvailable();
        boolean isJdbcStore = JDBC_STORE_CLASS_NAME.equals(runtime.store().getClass().getName());
        String storeType = isJdbcStore
                ? JaAgentProperties.StoreType.JDBC.name()
                : (properties != null
                        ? properties.getStore().getType().name()
                        : runtime.store().getClass().getSimpleName());
        DataSource dataSource = isJdbcStore ? dataSourceProvider.getIfAvailable() : null;
        return new JaAgentHealthIndicator(runtime, storeType, runtime.autoRecovery(), dataSource);
    }
}
