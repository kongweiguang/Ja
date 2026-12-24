/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.spring.actuator;

import io.github.kongweiguang.ja.agent.AgentRuntime;
import io.github.kongweiguang.ja.agent.run.RuntimeState;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * Lightweight Spring Actuator {@link HealthIndicator} exposing local Ja runtime liveness and
 * optional JDBC store/schema readiness without ever invoking a remote LLM provider.
 *
 * <p>{@link RuntimeState#RUNNING} maps to {@code UP} (unless the optional JDBC probe fails), while
 * {@link RuntimeState#DRAINING}, {@link RuntimeState#CLOSING}, and {@link RuntimeState#CLOSED} map
 * to {@code OUT_OF_SERVICE} so load balancers stop routing traffic promptly during graceful shutdown.
 *
 * @author kongweiguang
 */
public class JaAgentHealthIndicator implements HealthIndicator {
    private static final int VALIDATION_TIMEOUT_SECONDS = 2;
    private static final int EXPECTED_SCHEMA_VERSION = 1;
    private static final String SCHEMA_VERSION_QUERY =
            "SELECT schema_version FROM ja_schema_version WHERE component = 'agent-store'";

    private final Supplier<AgentRuntime> runtimeSupplier;
    private final String storeType;
    private final boolean autoRecovery;
    private final DataSource dataSource;

    /** Creates a health indicator reporting local runtime metrics without a JDBC probe. */
    public JaAgentHealthIndicator(AgentRuntime runtime, String storeType, boolean autoRecovery) {
        this(runtime, storeType, autoRecovery, null);
    }

    /**
     * Creates a health indicator with an optional JDBC {@link DataSource} probed via a lightweight
     * connection validity check and single-row {@code ja_schema_version} lookup.
     */
    public JaAgentHealthIndicator(
            AgentRuntime runtime, String storeType, boolean autoRecovery, DataSource dataSource) {
        this(requireRuntimeSupplier(runtime), storeType, autoRecovery, dataSource);
    }

    /**
     * Creates a health indicator backed by a live {@link AgentRuntime} supplier so hot-swapping
     * runtimes always report the active instance's health instead of a closed startup reference.
     */
    public JaAgentHealthIndicator(
            Supplier<AgentRuntime> runtimeSupplier, String storeType, boolean autoRecovery) {
        this(runtimeSupplier, storeType, autoRecovery, null);
    }

    /**
     * Creates a health indicator backed by a live {@link AgentRuntime} supplier and an optional
     * JDBC {@link DataSource} probe.
     */
    public JaAgentHealthIndicator(
            Supplier<AgentRuntime> runtimeSupplier,
            String storeType,
            boolean autoRecovery,
            DataSource dataSource) {
        this.runtimeSupplier = Objects.requireNonNull(runtimeSupplier, "runtimeSupplier");
        this.storeType = storeType == null || storeType.isBlank() ? "UNKNOWN" : storeType;
        this.autoRecovery = autoRecovery;
        this.dataSource = dataSource;
    }

    /** Validates a direct runtime reference eagerly while delegating to the supplier path. */
    private static Supplier<AgentRuntime> requireRuntimeSupplier(AgentRuntime runtime) {
        AgentRuntime required = Objects.requireNonNull(runtime, "runtime");
        return () -> required;
    }

    /** Computes current runtime health strictly from local state and optional JDBC probe. */
    @Override
    public Health health() {
        AgentRuntime runtime = runtimeSupplier.get();
        if (runtime == null) {
            Health.Builder builder = Health.down()
                    .withDetail("runtimeState", "UNAVAILABLE")
                    .withDetail("storeType", storeType)
                    .withDetail("autoRecovery", autoRecovery);
            if ("JDBC".equalsIgnoreCase(storeType) && dataSource != null) {
                probeJdbc(builder, null);
            }
            return builder.build();
        }
        RuntimeState state = runtime.state();
        Health.Builder builder = state == RuntimeState.RUNNING
                ? Health.up()
                : Health.outOfService();
        builder.withDetail("runtimeState", state.name())
                .withDetail("activeRuns", runtime.admissionController().activeGlobalRuns())
                .withDetail("activeTools", runtime.admissionController().activeGlobalTools())
                .withDetail("storeType", storeType)
                .withDetail("autoRecovery", autoRecovery);

        if ("JDBC".equalsIgnoreCase(storeType) && dataSource != null) {
            probeJdbc(builder, state);
        }
        return builder.build();
    }

    /** Checks database reachability and {@code agent-store} schema version with minimal overhead. */
    private void probeJdbc(Health.Builder builder, RuntimeState state) {
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.isValid(VALIDATION_TIMEOUT_SECONDS)) {
                builder.down()
                        .withDetail("store", "DOWN")
                        .withDetail("schema", "UNKNOWN");
                return;
            }
            builder.withDetail("store", "UP");
            try (PreparedStatement statement = connection.prepareStatement(SCHEMA_VERSION_QUERY);
                    ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    builder.down()
                            .withDetail("schema", "MISSING");
                    return;
                }
                int version = rows.getInt(1);
                builder.withDetail("schemaVersion", version);
                if (version != EXPECTED_SCHEMA_VERSION) {
                    builder.down()
                            .withDetail("schema", "MISMATCH");
                    return;
                }
                builder.withDetail("schema", "OK");
                if (state != null && state != RuntimeState.RUNNING) {
                    builder.outOfService();
                }
            }
        } catch (SQLException error) {
            builder.down(error)
                    .withDetail("store", "DOWN")
                    .withDetail("schema", "UNKNOWN");
        }
    }
}
