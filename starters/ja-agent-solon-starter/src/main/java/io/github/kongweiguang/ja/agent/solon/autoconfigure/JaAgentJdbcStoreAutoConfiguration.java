/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.solon.autoconfigure;

import io.github.kongweiguang.ja.agent.solon.properties.JaAgentProperties;
import io.github.kongweiguang.ja.agent.store.AgentStore;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentSchema;
import io.github.kongweiguang.ja.agent.store.jdbc.JdbcAgentStore;
import io.github.kongweiguang.ja.ai.json.JacksonJsonCodec;
import java.time.Clock;
import javax.sql.DataSource;
import org.noear.solon.core.AppContext;

/**
 * Optional Solon auto-configuration creating {@link JdbcAgentStore} when
 * {@code ja.agent.store.type=jdbc}.
 *
 * <p>Isolated in its own class so applications omitting {@code ja-agent-store-jdbc} never trigger
 * missing-class linkage errors. Missing {@link DataSource} beans and uninitialized schemas (when
 * {@code auto-install-schema=false}) fail fast immediately.
 *
 * @author kongweiguang
 */
public final class JaAgentJdbcStoreAutoConfiguration {
    private JaAgentJdbcStoreAutoConfiguration() {
    }

    /**
     * Resolves the container {@link DataSource}, installs or verifies the Ja 1.0 schema according
     * to {@code autoInstallSchema}, and returns a new {@link JdbcAgentStore}.
     *
     * @param context Solon application context
     * @param properties bound Ja agent properties
     * @param clock clock backing store timestamps and leases
     * @return durable JDBC store
     */
    public static AgentStore create(AppContext context, JaAgentProperties properties, Clock clock) {
        DataSource dataSource = context.getBean(DataSource.class);
        if (dataSource == null) {
            throw new IllegalStateException(
                    "ja.agent.store.type=jdbc requires a javax.sql.DataSource bean");
        }
        if (properties.getStore().isAutoInstallSchema()) {
            JdbcAgentSchema.install(dataSource);
        } else {
            JdbcAgentSchema.verify(dataSource);
        }
        return new JdbcAgentStore(dataSource, new JacksonJsonCodec(), clock);
    }
}
