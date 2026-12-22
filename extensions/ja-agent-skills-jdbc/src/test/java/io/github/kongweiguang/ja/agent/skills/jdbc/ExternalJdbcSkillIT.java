/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.kongweiguang.ja.agent.skills.SkillDescriptor;
import io.github.kongweiguang.ja.agent.skills.SkillDocument;
import io.github.kongweiguang.ja.agent.skills.SkillScope;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Dialect-neutral integration tests exercising {@link JdbcSkillSchema}, {@link JdbcSkillSource},
 * and {@link JdbcSkillWriter} against real PostgreSQL and MySQL instances configured via
 * {@code -Dja.jdbc.it.*} properties or matching {@code JA_JDBC_IT_*} environment variables.
 *
 * <p>All 3 tests are dialect-neutral so both PostgreSQL and MySQL runs execute with zero skipped
 * tests. MySQL-only collation rejection lives in {@link ExternalMysqlSkillCollationIT}.
 *
 * @author kongweiguang
 */
class ExternalJdbcSkillIT {
    private DataSource dataSource;

    /** Skips offline runs, validates reset opt-in and dialect, and installs a fresh verified schema. */
    @BeforeEach
    void prepareDatabase() throws SQLException {
        ExternalJdbcSkillSupport.OpenedDatabase opened =
                ExternalJdbcSkillSupport.openConfiguredDatabase();
        dataSource = opened.dataSource();
        ExternalJdbcSkillSupport.resetSkillSchema(dataSource);
        JdbcSkillSchema.install(dataSource);
        assertTrue(JdbcSkillSchema.verify(dataSource));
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
        assertTrue(JdbcSkillSchema.verify(nonAutoCommit));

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

    private String loadBody(SkillScope scope, String name) {
        return new JdbcSkillSource(dataSource, scope).load(name).orElseThrow().body();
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
}
