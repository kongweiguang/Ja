/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.store.jdbc;

import io.github.kongweiguang.ja.agent.session.SessionStorageException;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;

/**
 * Supported relational dialects and their large-object column type choices.
 *
 * <p>H2 compatibility modes are still H2 databases: their product name is {@code H2} and their
 * dialect must therefore remain {@link #H2}, while PostgreSQL mode uses the SQL-standard binary
 * large object declaration because H2 intentionally rejects the {@code BLOB} spelling in that
 * mode.
 *
 * @author kongweiguang
 */
public enum JdbcDialect {
    /** H2 database, including PostgreSQL and MySQL compatibility modes. */
    H2,
    /** PostgreSQL server. */
    POSTGRESQL,
    /** MySQL or MariaDB server. */
    MYSQL;

    /** Maximum InnoDB index key prefix length in bytes for MySQL 8.4 dynamic row format. */
    static final int MYSQL_MAX_INDEX_KEY_BYTES = 3072;
    /** Worst-case bytes per character for MySQL {@code utf8mb4} encoded index columns. */
    static final int MYSQL_UTF8MB4_BYTES_PER_CHAR = 4;

    /** Resolves the dialect from the live connection's database product name. */
    static JdbcDialect detect(Connection connection) throws SQLException {
        return fromProductName(connection.getMetaData().getDatabaseProductName());
    }

    /** Maps a JDBC database product name to a supported dialect. */
    static JdbcDialect fromProductName(String productName) {
        String normalized = productName == null
                ? ""
                : productName.toLowerCase(Locale.ROOT);
        if (normalized.contains("h2")) {
            return H2;
        }
        if (normalized.contains("postgres")) {
            return POSTGRESQL;
        }
        if (normalized.contains("mysql") || normalized.contains("mariadb")) {
            return MYSQL;
        }
        throw new SessionStorageException(
                "Unsupported JDBC database product: " + productName, null);
    }

    /** Returns the unbounded JSON column type for this dialect. */
    String largeJsonType() {
        return switch (this) {
            case H2 -> "CLOB";
            case POSTGRESQL -> "TEXT";
            case MYSQL -> "LONGTEXT";
            default -> throw new IllegalStateException("Unexpected JDBC dialect: " + this);
        };
    }

    /**
     * Returns whether this dialect supports {@code CREATE INDEX IF NOT EXISTS} directly.
     *
     * <p>MySQL rejects {@code IF NOT EXISTS} on {@code CREATE INDEX}, so the schema installer
     * probes database metadata before issuing index DDL for MySQL connections.
     */
    boolean supportsCreateIndexIfNotExists() {
        return this != MYSQL;
    }

    /**
     * Returns dialect-specific table options appended to generated DDL.
     *
     * <p>MySQL identity columns participate in primary keys, foreign keys, and operation-key lookups,
     * so every table explicitly uses the MySQL 8 {@code utf8mb4_0900_bin} collation. That UCA 9.0
     * binary collation has {@code NO PAD} comparison semantics, unlike the legacy
     * {@code utf8mb4_bin} collation whose {@code PAD SPACE} semantics make distinct Java identifiers
     * such as {@code "TenantA"} and {@code "TenantA "} compare equal in SQL. Column defaults inherit
     * the table collation.
     *
     * @return SQL table option suffix or an empty string for non-MySQL dialects
     */
    String tableOptions() {
        return this == MYSQL ? " DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin" : "";
    }

    /** Returns the binary attachment column type, accounting for H2 PostgreSQL compatibility mode. */
    String binaryType(boolean h2PostgresMode) {
        return switch (this) {
            case H2 -> h2PostgresMode ? "BINARY LARGE OBJECT" : "BLOB";
            case POSTGRESQL -> "BYTEA";
            case MYSQL -> "LONGBLOB";
            default -> throw new IllegalStateException("Unexpected JDBC dialect: " + this);
        };
    }

    /** Detects whether an H2 connection runs in PostgreSQL compatibility mode. */
    static boolean h2PostgresMode(Connection connection) throws SQLException {
        if (detect(connection) != H2) {
            return false;
        }
        String url = connection.getMetaData().getURL();
        if (url != null && url.toUpperCase(Locale.ROOT).contains("MODE=POSTGRESQL")) {
            return true;
        }
        try (java.sql.Statement statement = connection.createStatement();
                java.sql.ResultSet rows = statement.executeQuery(
                        "SELECT SETTING_VALUE FROM INFORMATION_SCHEMA.SETTINGS "
                                + "WHERE SETTING_NAME = 'MODE'")) {
            while (rows.next()) {
                String mode = rows.getString(1);
                if (mode != null && mode.toLowerCase(Locale.ROOT).contains("postgres")) {
                    return true;
                }
            }
        } catch (SQLException ignored) {
            return false;
        }
        return false;
    }
}
