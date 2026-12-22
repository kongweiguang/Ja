/* SPDX-License-Identifier: Apache-2.0 */
package io.github.kongweiguang.ja.agent.skills.jdbc;

import io.github.kongweiguang.ja.agent.skills.SkillSourceException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.ZoneOffset;
import java.util.Calendar;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import javax.sql.DataSource;

/**
 * Idempotent installer and shared JDBC helpers for the single {@code ja_skill} table.
 *
 * <p>Standard ANSI SQL is used for H2, PostgreSQL, and MySQL so this module stays minimal without
 * a dialect abstraction hierarchy. MySQL/MariaDB is the only special case because its {@code TEXT}
 * type caps at 64 KiB, well below {@code SkillDocument.MAX_BODY_LENGTH}.
 *
 * @author kongweiguang
 */
public final class JdbcSkillSchema {
    /** Table name storing tenant- and namespace-partitioned skills. */
    public static final String TABLE_NAME = "ja_skill";

    private static final String CREATE_TABLE_STANDARD = """
            CREATE TABLE IF NOT EXISTS ja_skill (
                tenant_id VARCHAR(128) NOT NULL,
                namespace VARCHAR(128) NOT NULL,
                name VARCHAR(64) NOT NULL,
                description VARCHAR(1024) NOT NULL,
                body TEXT NOT NULL,
                disable_model_invocation BOOLEAN NOT NULL DEFAULT FALSE,
                updated_at TIMESTAMP NOT NULL,
                PRIMARY KEY (tenant_id, namespace, name)
            )
            """;

    private static final String CREATE_TABLE_MYSQL = """
            CREATE TABLE IF NOT EXISTS ja_skill (
                tenant_id VARCHAR(128) NOT NULL,
                namespace VARCHAR(128) NOT NULL,
                name VARCHAR(64) NOT NULL,
                description VARCHAR(1024) NOT NULL,
                body LONGTEXT NOT NULL,
                disable_model_invocation BOOLEAN NOT NULL DEFAULT FALSE,
                updated_at TIMESTAMP NOT NULL,
                PRIMARY KEY (tenant_id, namespace, name)
            )
            """;

    private static final TimeZone UTC = TimeZone.getTimeZone(ZoneOffset.UTC);

    /** Utility class; not intended for instantiation. */
    private JdbcSkillSchema() {
    }

    /**
     * Installs the {@code ja_skill} table if it does not already exist.
     *
     * @param dataSource target JDBC data source
     * @throws SkillSourceException if schema installation fails
     */
    public static void install(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(createTableSql(connection));
        } catch (SQLException error) {
            throw new SkillSourceException(safeSqlMessage("install ja_skill schema", error), error);
        }
    }

    /** Picks MySQL's {@code LONGTEXT} variant when needed while keeping one minimal DDL path. */
    private static String createTableSql(Connection connection) throws SQLException {
        String product = connection.getMetaData().getDatabaseProductName();
        String normalized = product == null ? "" : product.toLowerCase(Locale.ROOT);
        if (normalized.contains("mysql") || normalized.contains("mariadb")) {
            return CREATE_TABLE_MYSQL;
        }
        return CREATE_TABLE_STANDARD;
    }

    /** Returns a fresh UTC calendar per JDBC call to avoid shared mutable state and timezone drift. */
    static Calendar utcCalendar() {
        return Calendar.getInstance(UTC);
    }

    /** Formats a safe SQL error summary without exposing connection strings or credentials. */
    static String safeSqlMessage(String action, SQLException error) {
        String sqlState = error.getSQLState();
        String state = sqlState == null || sqlState.isBlank() ? "unknown" : sqlState;
        return "Failed to " + action + " (sqlState=" + state + ", errorCode=" + error.getErrorCode() + ")";
    }
}
