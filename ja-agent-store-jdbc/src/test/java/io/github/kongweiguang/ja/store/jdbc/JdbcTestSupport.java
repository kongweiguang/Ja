/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;

/**
 * Shared deterministic H2 fixtures for the clean-slate Ja 1.0 JDBC adapter tests.
 *
 * @author kongweiguang
 */
final class JdbcTestSupport {
    private static final Set<String> KNOWN_TABLES = Set.copyOf(JdbcSessionSchema.allTables());

    private JdbcTestSupport() {
    }

    /** Creates an isolated in-memory H2 database staying alive across borrowed connections. */
    static JdbcDataSource dataSource(String mode) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1" + mode);
        dataSource.setUser("sa");
        dataSource.setPassword("");
        return dataSource;
    }

    /** Installs the 10-table schema and constructs a default {@link JdbcSessionStore}. */
    static JdbcSessionStore store(DataSource dataSource) {
        JdbcSessionSchema.install(dataSource);
        return new JdbcSessionStore(dataSource);
    }

    /** Creates a message entry with millisecond timestamps matching relational storage. */
    static SessionEntry entry(String sessionId, String id, String parentId, long revision) {
        return entry(sessionId, id, parentId, revision, "payload-" + id);
    }

    /** Creates a message entry with caller-supplied text for isolation assertions. */
    static SessionEntry entry(
            String sessionId, String id, String parentId, long revision, String text) {
        return SessionEntry.message(
                id,
                sessionId,
                parentId,
                revision,
                UserMessage.text(text),
                Instant.ofEpochMilli(1_700_000_000_000L + revision));
    }

    /** Sets a deterministic {@code updated_at_ms} value for pagination ordering assertions. */
    static void setUpdatedAt(DataSource dataSource, SessionKey key, long updatedAtMs)
            throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE ja_session SET updated_at_ms = ? "
                                + "WHERE tenant_id = ? AND user_id = ? AND session_id = ?")) {
            statement.setLong(1, updatedAtMs);
            statement.setString(2, key.tenantId());
            statement.setString(3, key.userId());
            statement.setString(4, key.sessionId());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Missing pagination fixture session: " + key.sessionId());
            }
        }
    }

    /** Counts rows in one of the 10 Ja 1.0 schema tables. */
    static int count(DataSource dataSource, String table) throws SQLException {
        if (!KNOWN_TABLES.contains(table)) {
            throw new IllegalArgumentException("Unknown test table: " + table);
        }
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            row.next();
            return row.getInt(1);
        }
    }
}
