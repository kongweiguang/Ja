/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.skills.SkillDescriptor;
import io.github.kongweiguang.ja.agent.skills.SkillDocument;
import io.github.kongweiguang.ja.agent.skills.SkillScope;
import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises {@link JdbcSkillSchema}, {@link JdbcSkillSource}, and {@link JdbcSkillWriter} against
 * real PostgreSQL and MySQL instances configured via {@code -Dja.jdbc.it.*} properties or matching
 * {@code JA_JDBC_IT_*} environment variables.
 *
 * <p>Skips cleanly offline when no external URL is configured and refuses destructive resets unless
 * {@code -Dja.jdbc.it.allowReset=true} is set for a disposable database.
 *
 * @author kongweiguang
 */
class ExternalJdbcSkillIT {
    private DataSource dataSource;
    private boolean mysql;

    /** Skips offline runs, validates reset opt-in and dialect, and installs a fresh table. */
    @BeforeEach
    void prepareDatabase() throws SQLException {
        Settings settings = Settings.read();
        Assumptions.assumeTrue(
                settings.isConfigured(),
                "Skipping external JDBC skill IT: set -Dja.jdbc.it.url or JA_JDBC_IT_URL");
        settings.requireResetAllowed();
        dataSource = new DriverManagerDataSource(
                settings.url(), settings.username(), settings.password());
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
        dropSkillTable();
        JdbcSkillSchema.install(dataSource);
    }

    /** Verifies exact-case, accent, namespace, and trailing-space SQL identity isolation. */
    @Test
    void isolatesCaseAccentNamespaceAndTrailingSpaceIdentities() throws SQLException {
        SkillScope upper = SkillScope.of("Acme", "ns-alpha");
        SkillScope lower = SkillScope.of("acme", "ns-alpha");
        SkillScope accented = SkillScope.of("café", "ns-alpha");
        SkillScope plain = SkillScope.of("cafe", "ns-alpha");
        SkillScope otherNs = SkillScope.of("Acme", "ns-beta");

        new JdbcSkillWriter(dataSource, upper).save(document("shared", "Upper", "BODY_UPPER", false));
        new JdbcSkillWriter(dataSource, lower).save(document("shared", "Lower", "BODY_LOWER", false));
        new JdbcSkillWriter(dataSource, accented).save(document("shared", "Accented", "BODY_ACCENT", false));
        new JdbcSkillWriter(dataSource, plain).save(document("shared", "Plain", "BODY_PLAIN", false));
        new JdbcSkillWriter(dataSource, otherNs).save(document("shared", "OtherNs", "BODY_OTHER_NS", false));

        // Also insert a trailing-space tenant at raw SQL level to verify NO PAD PK enforcement.
        insertRaw("Acme ", "ns-alpha", "shared", "Padded", "BODY_PADDED");

        assertAll(
                () -> assertEquals("BODY_UPPER", loadBody(upper, "shared")),
                () -> assertEquals("BODY_LOWER", loadBody(lower, "shared")),
                () -> assertEquals("BODY_ACCENT", loadBody(accented, "shared")),
                () -> assertEquals("BODY_PLAIN", loadBody(plain, "shared")),
                () -> assertEquals("BODY_OTHER_NS", loadBody(otherNs, "shared")),
                () -> assertEquals(6, countRows()));
    }

    /** Verifies install, save, and delete commit explicitly on {@code autoCommit=false} connections. */
    @Test
    void installSaveAndDeleteCommitOnNonAutoCommitConnections() {
        DataSource nonAutoCommit = nonAutoCommitDataSource(dataSource);
        JdbcSkillSchema.install(nonAutoCommit);

        SkillScope scope = SkillScope.of("tx-tenant", "tx-ns");
        JdbcSkillWriter writer = new JdbcSkillWriter(nonAutoCommit, scope);
        writer.save(document("tx-skill", "tx desc", "TX_BODY", false));

        JdbcSkillSource freshReader = new JdbcSkillSource(dataSource, scope);
        assertEquals("TX_BODY", freshReader.load("tx-skill").orElseThrow().body());

        assertTrue(writer.delete("tx-skill"));
        assertFalse(writer.delete("tx-skill"));
        assertTrue(freshReader.load("tx-skill").isEmpty());
    }

    /** Verifies same-content upsert idempotency and concurrent writers against a live database. */
    @Test
    void idempotentUpsertAndConcurrentWritersSucceed() throws Exception {
        SkillScope scope = SkillScope.of("race-tenant", "default");
        JdbcSkillWriter writer = new JdbcSkillWriter(dataSource, scope);
        JdbcSkillSource source = new JdbcSkillSource(dataSource, scope);

        SkillDocument same = document("same-skill", "Same", "SAME_BODY", false);
        writer.save(same);
        writer.save(same);
        assertEquals(1, source.list(new ArrayList<>()).size());

        int writers = 8;
        CountDownLatch ready = new CountDownLatch(writers);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<SkillDescriptor>> outcomes = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int index = 0; index < writers; index++) {
                int version = index;
                outcomes.add(executor.submit(() -> {
                    ready.countDown();
                    go.await();
                    return writer.save(document("race-skill", "desc-" + version, "body-" + version, false));
                }));
            }
            assertTrue(ready.await(15, TimeUnit.SECONDS));
            go.countDown();
            for (Future<SkillDescriptor> future : outcomes) {
                assertEquals("race-skill", future.get(30, TimeUnit.SECONDS).name());
            }
        }
        assertEquals(2, source.list(new ArrayList<>()).size());
    }

    /** Verifies MySQL installation fails fast if an existing {@code ja_skill} table uses a weak collation. */
    @Test
    void mysqlRejectsExistingCaseInsensitiveOrPadSpaceCollation() throws SQLException {
        Assumptions.assumeTrue(mysql, "MySQL-specific collation verification");
        dropSkillTable();
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ja_skill (
                        tenant_id VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci NOT NULL,
                        namespace VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
                        name VARCHAR(64) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
                        description VARCHAR(1024) NOT NULL,
                        body LONGTEXT NOT NULL,
                        disable_model_invocation BOOLEAN NOT NULL DEFAULT FALSE,
                        updated_at TIMESTAMP NOT NULL,
                        PRIMARY KEY (tenant_id, namespace, name)
                    ) ENGINE=InnoDB
                    """);
        }
        SkillSourceException error = assertThrows(
                SkillSourceException.class, () -> JdbcSkillSchema.install(dataSource));
        assertTrue(error.getMessage().contains("utf8mb4_0900_bin"));
    }

    private String loadBody(SkillScope scope, String name) {
        return new JdbcSkillSource(dataSource, scope).load(name).orElseThrow().body();
    }

    private void dropSkillTable() throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS ja_skill");
        }
    }

    private void insertRaw(String tenant, String namespace, String name, String desc, String body)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO ja_skill (tenant_id, namespace, name, description, body, "
                                + "disable_model_invocation, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, tenant);
            statement.setString(2, namespace);
            statement.setString(3, name);
            statement.setString(4, desc);
            statement.setString(5, body);
            statement.setBoolean(6, false);
            statement.setTimestamp(7, Timestamp.from(Instant.now()), JdbcSkillSchema.utcCalendar());
            statement.executeUpdate();
        }
    }

    private int countRows() throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM ja_skill")) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private static SkillDocument document(
            String name, String description, String body, boolean disableModelInvocation) {
        return new SkillDocument(
                new SkillDescriptor(
                        name, description, "input", List.of(), disableModelInvocation, "input:" + name),
                body);
    }

    private static DataSource nonAutoCommitDataSource(DataSource delegate) {
        return (DataSource) Proxy.newProxyInstance(
                DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        Connection connection = (Connection) method.invoke(delegate, args);
                        connection.setAutoCommit(false);
                        return connection;
                    }
                    return method.invoke(delegate, args);
                });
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
