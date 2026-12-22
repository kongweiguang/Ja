/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.sql.DataSource;

/**
 * Physical-schema assertions and teardown helpers shared by external PostgreSQL and MySQL ITs.
 *
 * @author kongweiguang
 */
final class ExternalJdbcDatabaseSupport {
    private static final List<String> TABLES_IN_DROP_ORDER = reverseTables();

    private ExternalJdbcDatabaseSupport() {
    }

    /**
     * Proves SQL equality and the composite primary key keep trailing-space tenant values distinct.
     *
     * <p>{@code SessionKey} rejects padded inputs at the domain layer, so these rows intentionally
     * use direct JDBC against the production table definition.
     */
    static void assertSqlIdentityValuesAreDistinct(
            DataSource dataSource, JdbcDialect dialect, String unpadded, String padded)
            throws SQLException {
        String comparison = "SELECT CASE WHEN ? = ? THEN 1 ELSE 0 END";
        if (dialect == JdbcDialect.MYSQL) {
            comparison = "SELECT CASE WHEN CAST(? AS CHAR CHARACTER SET utf8mb4) "
                    + "COLLATE utf8mb4_0900_bin = CAST(? AS CHAR CHARACTER SET utf8mb4) "
                    + "COLLATE utf8mb4_0900_bin THEN 1 ELSE 0 END";
        }
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(comparison)) {
                statement.setString(1, unpadded);
                statement.setString(2, padded);
                try (ResultSet row = statement.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals(
                            0,
                            row.getInt(1),
                            "Trailing-space identity must remain distinct in SQL");
                }
            }
            String insert = "INSERT INTO ja_session "
                    + "(tenant_id, user_id, session_id, version, metadata_json, "
                    + "created_at_ms, updated_at_ms) VALUES (?, ?, ?, 0, '{}', 0, 0)";
            try (PreparedStatement statement = connection.prepareStatement(insert)) {
                statement.setString(1, unpadded);
                statement.setString(2, "identity-user");
                statement.setString(3, "identity-exact");
                assertEquals(1, statement.executeUpdate());
                statement.setString(1, padded);
                assertEquals(1, statement.executeUpdate());
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM ja_session WHERE user_id = ? AND session_id = ?")) {
                statement.setString(1, "identity-user");
                statement.setString(2, "identity-exact");
                try (ResultSet row = statement.executeQuery()) {
                    assertTrue(row.next());
                    assertEquals(2, row.getInt(1));
                }
            }
        }
    }

    /** Confirms MySQL installed the {@code NO PAD} {@code utf8mb4_0900_bin} collation. */
    static void assertMysqlNoPadCollation(DataSource dataSource) throws SQLException {
        String sql = "SELECT TABLE_COLLATION FROM information_schema.TABLES "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ja_session'";
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery(sql)) {
            assertTrue(row.next(), "ja_session must be visible in information_schema");
            assertEquals("utf8mb4_0900_bin", row.getString(1));
        }
    }

    /** Drops all 10 Ja 1.0 tables in reverse foreign-key order for clean reruns. */
    static void dropJaTables(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            for (String table : TABLES_IN_DROP_ORDER) {
                statement.execute("DROP TABLE IF EXISTS " + table);
            }
        }
    }

    private static List<String> reverseTables() {
        List<String> reversed = new ArrayList<>(JdbcAgentSchema.allTables());
        Collections.reverse(reversed);
        return List.copyOf(reversed);
    }
}
