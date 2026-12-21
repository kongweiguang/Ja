/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.store.jdbc;

import io.github.kongweiguang.ja.ai.domain.model.UserMessage;
import io.github.kongweiguang.ja.agent.domain.session.SessionEntry;
import io.github.kongweiguang.ja.agent.domain.session.SessionKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.UUID;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;

/**
 * Shared deterministic H2 fixtures for the JDBC adapter tests.
 *
 * @author kongweiguang
 */
final class JdbcTestSupport {
    private JdbcTestSupport() {
    }

    /** Creates an isolated in-memory database which remains available across borrowed connections. */
    static JdbcDataSource dataSource(String mode) {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1" + mode);
        dataSource.setUser("sa");
        dataSource.setPassword("");
        return dataSource;
    }

    /** Installs the schema and creates a store using the production default codec. */
    static JdbcSessionStore store(DataSource dataSource) {
        JdbcSessionSchema.install(dataSource);
        return new JdbcSessionStore(dataSource);
    }

    /** Creates a message entry with millisecond timestamps matching the relational schema. */
    static SessionEntry entry(String sessionId, String id, String parentId, long revision) {
        return SessionEntry.message(
                id,
                sessionId,
                parentId,
                revision,
                UserMessage.text("payload-" + id),
                Instant.ofEpochMilli(1_700_000_000_000L + revision));
    }

    /** Sets a deterministic header timestamp for pagination ordering assertions. */
    static void setUpdatedAt(DataSource dataSource, SessionKey key, long updatedAtMs) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE ja_session SET updated_at_ms = ? "
                                + "WHERE tenant_id = ? AND user_id = ? AND id = ?")) {
            statement.setLong(1, updatedAtMs);
            statement.setString(2, key.tenantId());
            statement.setString(3, key.userId());
            statement.setString(4, key.sessionId());
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Missing pagination fixture session: " + key.sessionId());
            }
        }
    }

    /** Creates a message entry with caller-supplied text for tenant isolation assertions. */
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

    /** Counts rows in one of the fixed schema tables. */
    static int count(DataSource dataSource, String table) throws SQLException {
        if (!table.equals(JdbcSessionSchema.SESSION_TABLE)
                && !table.equals(JdbcSessionSchema.ENTRY_TABLE)
                && !table.equals(JdbcSessionSchema.OPERATION_TABLE)
                && !table.equals(JdbcSessionSchema.RUN_TABLE)
                && !table.equals(JdbcSessionSchema.APPROVAL_BATCH_TABLE)
                && !table.equals(JdbcSessionSchema.APPROVAL_REQUEST_TABLE)
                && !table.equals(JdbcSessionSchema.ATTACHMENT_TABLE)) {
            throw new IllegalArgumentException("Unknown test table");
        }
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
            row.next();
            return row.getInt(1);
        }
    }
}
