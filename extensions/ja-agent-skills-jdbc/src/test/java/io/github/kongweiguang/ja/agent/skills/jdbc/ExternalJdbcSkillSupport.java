/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Objects;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;

/**
 * Shared settings, {@link DataSource}, and reset helpers for external JDBC skill integration tests.
 *
 * @author kongweiguang
 */
final class ExternalJdbcSkillSupport {
    private ExternalJdbcSkillSupport() {
    }

    /**
     * Resolves an external database configured via {@code -Dja.jdbc.it.*} or {@code JA_JDBC_IT_*},
     * skipping cleanly when unconfigured and refusing destructive resets without explicit opt-in.
     */
    static OpenedDatabase openConfiguredDatabase() throws SQLException {
        Settings settings = Settings.read();
        Assumptions.assumeTrue(
                settings.isConfigured(),
                "Skipping external JDBC skill IT: set -Dja.jdbc.it.url or JA_JDBC_IT_URL");
        settings.requireResetAllowed();
        DataSource dataSource = new DriverManagerDataSource(
                settings.url(), settings.username(), settings.password());
        boolean mysql;
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            mysql = JdbcSkillSchema.isMysqlFamily(product);
            if (settings.dialect() != null) {
                String expected = settings.dialect().trim().toUpperCase(Locale.ROOT);
                if ("MYSQL".equals(expected)) {
                    assertTrue(mysql, "Expected MySQL/MariaDB product but got: " + product);
                } else if ("POSTGRESQL".equals(expected)) {
                    assertTrue(
                            product != null && product.toLowerCase(Locale.ROOT).contains("postgres"),
                            "Expected PostgreSQL product but got: " + product);
                }
            }
        }
        return new OpenedDatabase(dataSource, mysql);
    }

    /**
     * Drops {@code ja_skill} and clears only the {@code agent-skills} row from
     * {@code ja_schema_version} (when present) so sibling store IT tables are left undisturbed.
     */
    static void resetSkillSchema(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS " + JdbcSkillSchema.TABLE_NAME);
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement deleteVersion = connection.prepareStatement(
                        "DELETE FROM " + JdbcSkillSchema.SCHEMA_VERSION_TABLE
                                + " WHERE component = ?")) {
            deleteVersion.setString(1, JdbcSkillSchema.COMPONENT);
            deleteVersion.executeUpdate();
        } catch (SQLException error) {
            // Ignore only when ja_schema_version has not been created yet.
            String state = error.getSQLState();
            if (!"42P01".equals(state) && !"42S02".equals(state) && error.getErrorCode() != 1146) {
                throw error;
            }
        }
    }

    /** Opened external DataSource paired with whether the target database is MySQL/MariaDB. */
    record OpenedDatabase(DataSource dataSource, boolean mysql) {
    }

    /** External database settings matching {@code ExternalJdbcDatabaseSettings}. */
    private record Settings(
            String url, String username, String password, String dialect, boolean allowReset) {
        private static Settings read() {
            return new Settings(
                    setting("ja.jdbc.it.url", "JA_JDBC_IT_URL"),
                    setting("ja.jdbc.it.username", "JA_JDBC_IT_USERNAME"),
                    setting("ja.jdbc.it.password", "JA_JDBC_IT_PASSWORD"),
                    setting("ja.jdbc.it.dialect", "JA_JDBC_IT_DIALECT"),
                    Boolean.parseBoolean(setting("ja.jdbc.it.allowReset", "JA_JDBC_IT_ALLOW_RESET")));
        }

        private static String setting(String property, String environment) {
            String value = System.getProperty(property);
            if (value == null || value.isBlank()) {
                value = System.getenv(environment);
            }
            return value == null || value.isBlank() ? null : value;
        }

        private boolean isConfigured() {
            return url != null && !url.isBlank();
        }

        private void requireResetAllowed() {
            if (!allowReset) {
                throw new IllegalStateException(
                        "Refusing destructive schema reset without -Dja.jdbc.it.allowReset=true "
                                + "on a disposable test database");
            }
        }
    }

    /** Minimal DriverManager-backed DataSource for external JDBC integration tests. */
    private static final class DriverManagerDataSource implements DataSource {
        private final String url;
        private final String username;
        private final String password;

        private DriverManagerDataSource(String url, String username, String password) {
            this.url = Objects.requireNonNull(url, "url");
            this.username = username;
            this.password = password;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return username == null
                    ? DriverManager.getConnection(url)
                    : DriverManager.getConnection(url, username, password == null ? "" : password);
        }

        @Override
        public Connection getConnection(String user, String secret) throws SQLException {
            return DriverManager.getConnection(url, user, secret);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getLogger("java.sql");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            if (iface.isInstance(this)) {
                return iface.cast(this);
            }
            throw new SQLException("Not a wrapper for " + iface.getName());
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return iface.isInstance(this);
        }
    }
}
